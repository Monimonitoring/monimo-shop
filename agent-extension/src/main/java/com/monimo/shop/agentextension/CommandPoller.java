package com.monimo.shop.agentextension;

import io.opentelemetry.api.impl.InstrumentationUtil;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 일꾼 스레드의 일. Collector 에 "명령 있어?" 를 묻고(롱폴링), 명령이 오면 덤프를 떠서 회신 주소로 보낸다.
 *
 * <pre>
 * loop {
 *   GET {collector}/agent/commands?service=…&instance=…   (Collector 는 최대 25초 붙잡는다, 우리는 30초까지 기다린다)
 *     204       → 명령 없음, 곧바로 다시 묻는다
 *     200       → THREAD_DUMP 면 count 장을 interval_ms 간격으로 뜬 묶음 → POST {reply_to}/agent/commands/{id}/result (1초 간격 3번까지)
 *                 읽을 수 없는 본문이면 백오프 (주소가 Collector 가 아닌 곳을 가리킬 때 고속 루프를 막는다)
 *     409       → 같은 이름표의 다른 JVM 이 폴링 중 (이름표 중복 설정). 백오프
 *     그 밖     → 1 → 60초 백오프 뒤 다시
 * }
 * </pre>
 *
 * 모든 HTTP 호출은 InstrumentationUtil.suppressInstrumentation 으로 감싼다. 안 감싸면 에이전트가 이 호출도
 * 스팬으로 남겨 25초마다 가짜 트레이스가 쌓인다 (#34 research ⑤ 시험 : 감싸면 0개, 안 감싸면 2개).
 */
final class CommandPoller implements Runnable {

    static final String TOKEN_HEADER = "X-Monimo-Agent-Token";
    static final Duration POLL_TIMEOUT = Duration.ofSeconds(30);   // Collector 대기(25초)보다 길게
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    static final Duration RESULT_TIMEOUT = Duration.ofSeconds(10);
    static final int RESULT_ATTEMPTS = 3;
    static final long RESULT_RETRY_MILLIS = 1_000;

    private static final Logger log = Logger.getLogger(CommandPoller.class.getName());

    private final ExtensionConfig config;
    private final HttpClient http;
    private final ThreadDumper dumper;
    private final Backoff backoff = new Backoff();
    private String lastFailure;

    CommandPoller(ExtensionConfig config) {
        this(config, HttpClient.newBuilder()
                // pg-stub 때처럼 h2c 업그레이드로 끊기지 않게 HTTP/1.1 로 고정한다 (shop #20)
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build(), new ThreadDumper());
    }

    CommandPoller(ExtensionConfig config, HttpClient http, ThreadDumper dumper) {
        this.config = config;
        this.http = http;
        this.dumper = dumper;
    }

    @Override
    public void run() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (!pollOnce()) sleep(backoff.nextDelayMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable e) {
                // Collector 가 꺼져 있거나 재시작 중. 다음 GET 이 새 연결로 나가므로 따로 재연결 코드는 없다.
                // Exception 이 아니라 Throwable 을 잡는다 : Error(에이전트 버전 불일치 · 메모리)로 일꾼이 조용히 죽으면 다시 뜨지 않는다.
                // 같은 종류의 실패는 처음 한 번만 WARNING (Collector 가 꺼진 동안 로그가 넘치지 않게)
                String kind = e.getClass().getName();
                if (!kind.equals(lastFailure)) {
                    log.log(Level.WARNING, "[monimo] 명령 폴링 실패 (같은 실패는 다시 안 찍는다) : " + e);
                    lastFailure = kind;
                }
                try {
                    sleep(backoff.nextDelayMillis());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** 한 번 묻는다. 정상(200 · 204)이면 true, 백오프가 필요하면 false */
    boolean pollOnce() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(pollUri())
                .timeout(POLL_TIMEOUT)
                .header(TOKEN_HEADER, config.token())
                .GET()
                .build();
        HttpResponse<String> response = quietly(() -> http.send(request, HttpResponse.BodyHandlers.ofString()));
        if (response.statusCode() == 204) {
            backoff.reset();
            lastFailure = null;
            return true;
        }
        if (response.statusCode() != 200) {
            log.warning("[monimo] Collector 가 명령 폴링에 " + response.statusCode() + " 로 답했다 (401 이면 토큰 확인)");
            return false;
        }
        Command command = Command.parse(response.body());
        if (command == null) {
            log.warning("[monimo] 명령으로 읽을 수 없는 200 응답 (Collector 주소 확인) : " + abbreviate(response.body()));
            return false;
        }
        backoff.reset();
        lastFailure = null;
        // THREAD_DUMP 말고는 무시한다. Collector 가 뚫려도 쇼핑몰에서 임의 동작을 시킬 수 없게 (합의안 4)
        if (!Command.THREAD_DUMP.equals(command.type())) {
            log.warning("[monimo] 모르는 명령을 무시했다 : " + command.type());
            return true;
        }
        sendResult(command, dumpBatch(command));
        return true;
    }

    /**
     * count 장을 첫 장 시작 기준 interval_ms 간격(0 · interval · 2×interval …)으로 떠서 dumps 에 담는다. 간격이 일정해야 장 사이
     * cpu= 차이를 같은 길이로 비교할 수 있다. 중간 장에서 실패하면 뜬 장까지만 준다 — 각 장은 그 자체로 완전한 덤프이고,
     * 실패하는 때가 바로 문제가 난 순간이라 버리지 않는다. 첫 장부터 실패하면 그대로 던진다(결과 없음 = Collector 504)
     */
    List<ThreadDumper.Dump> dumpBatch(Command command) throws InterruptedException {
        List<ThreadDumper.Dump> dumps = new ArrayList<>();
        long start = System.nanoTime();
        for (int i = 0; i < command.count(); i++) {
            long waitNanos = start + i * command.intervalMs() * 1_000_000L - System.nanoTime();
            if (waitNanos > 0) Thread.sleep(waitNanos / 1_000_000L, (int) (waitNanos % 1_000_000L));
            try {
                dumps.add(dumper.dump());
            } catch (Throwable e) {
                if (dumps.isEmpty()) throw e;
                log.log(Level.WARNING, "[monimo] 덤프 " + (i + 1) + "/" + command.count() + " 장째 실패, 뜬 " + dumps.size() + "장만 보낸다 : " + e);
                break;
            }
        }
        return dumps;
    }

    /** 덤프 묶음을 명령을 준 Collector(reply_to)로 보낸다. 실패하면 1초 간격 3번까지, 그래도 안 되면 로그만 남기고 버린다 */
    void sendResult(Command command, List<ThreadDumper.Dump> dumps) throws InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(stripSlash(command.replyTo()) + "/agent/commands/"
                        + URLEncoder.encode(command.commandId(), StandardCharsets.UTF_8) + "/result"))
                .timeout(RESULT_TIMEOUT)
                .header(TOKEN_HEADER, config.token())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(resultJson(dumps)))
                .build();
        for (int attempt = 1; attempt <= RESULT_ATTEMPTS; attempt++) {
            try {
                int status = quietly(() -> http.send(request, HttpResponse.BodyHandlers.discarding())).statusCode();
                if (status == 200) return;
                // 404 = Collector 가 이미 기다리기를 끝냈다(시간 초과). 다시 보내도 받을 쪽이 없다
                if (status == 404) {
                    log.warning("[monimo] 덤프 결과를 받을 명령이 이미 끝났다 : " + command.commandId());
                    return;
                }
                log.warning("[monimo] 덤프 결과 전송 " + attempt + "회 실패 : " + status);
            } catch (Exception e) {
                if (e instanceof InterruptedException ie) throw ie;
                log.warning("[monimo] 덤프 결과 전송 " + attempt + "회 실패 : " + e);
            }
            if (attempt < RESULT_ATTEMPTS) sleep(RESULT_RETRY_MILLIS);
        }
    }

    /**
     * {service, instance, format, dumps: [{seq, taken_at, elapsed_ms, thread_count, dump}, …]}.
     * 맨 위의 taken_at · elapsed_ms · thread_count · dump 는 첫 장 값이다 — 묶음 이전 API server 는 이것만 읽는다
     */
    String resultJson(List<ThreadDumper.Dump> dumps) {
        ThreadDumper.Dump first = dumps.get(0);
        StringBuilder b = new StringBuilder("{\"service\":").append(Json.quote(config.service()))
                .append(",\"instance\":").append(Json.quote(config.instance()))
                .append(",\"format\":\"jstack\"");
        fields(first, b);
        b.append(",\"dumps\":[");
        for (int i = 0; i < dumps.size(); i++) {
            if (i > 0) b.append(',');
            b.append("{\"seq\":").append(i + 1);
            fields(dumps.get(i), b);
            b.append('}');
        }
        return b.append("]}").toString();
    }

    private static void fields(ThreadDumper.Dump dump, StringBuilder b) {
        b.append(",\"taken_at\":").append(Json.quote(dump.takenAt().toString()))
                .append(",\"elapsed_ms\":").append(dump.elapsedMs())
                .append(",\"thread_count\":").append(dump.threadCount())
                .append(",\"dump\":").append(Json.quote(dump.text()));
    }

    URI pollUri() {
        return URI.create(stripSlash(config.collectorUrl()) + "/agent/commands?service="
                + URLEncoder.encode(config.service(), StandardCharsets.UTF_8)
                + "&instance=" + URLEncoder.encode(config.instance(), StandardCharsets.UTF_8));
    }

    /** 이 블록 안의 HTTP 호출은 에이전트가 스팬으로 남기지 않는다 */
    private static <T> T quietly(Callable<T> call) throws Exception {
        Object[] result = new Object[1];
        Exception[] error = new Exception[1];
        InstrumentationUtil.suppressInstrumentation(() -> {
            try {
                result[0] = call.call();
            } catch (Exception e) {
                error[0] = e;
            }
        });
        if (error[0] != null) throw error[0];
        @SuppressWarnings("unchecked")
        T value = (T) result[0];
        return value;
    }

    private static String abbreviate(String s) {
        return s == null || s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static void sleep(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }
}
