package com.monimo.shop.agentextension;

/**
 * Collector 가 GET /agent/commands 의 200 응답으로 주는 명령.
 * {"command_id":"…","type":"THREAD_DUMP","reply_to":"http://collector-0.collector:8081","timeout_ms":10000,"count":3,"interval_ms":3000}
 *
 * <p>count 장을 interval_ms 간격으로 떠서 한 번에 회신한다(덤프 묶음). 없으면 한 장 — 묶음 이전 Collector 가 주는 명령.
 *
 * <p>reply_to 는 명령을 준 Collector 자신의 주소다. 결과는 Service 이름이 아니라 이 주소로 보낸다 (합의안 2 :
 * Collector 가 여러 대면 다른 Collector 로 가 버려 기다리는 쪽이 못 받는다).
 */
record Command(String commandId, String type, String replyTo, long timeoutMs, int count, long intervalMs) {

    static final String THREAD_DUMP = "THREAD_DUMP";
    static final int MAX_COUNT = 5;
    static final long MAX_INTERVAL_MILLIS = 10_000;

    /** 한 장짜리 명령 */
    Command(String commandId, String type, String replyTo, long timeoutMs) {
        this(commandId, type, replyTo, timeoutMs, 1, 0);
    }

    /** 명령 JSON 을 읽는다. 라이브러리를 쓰지 않으려고 평평한 객체만 읽는 작은 파서(Json)를 쓴다. 모양이 틀리면 null */
    static Command parse(String body) {
        var fields = Json.parseFlatObject(body);
        if (fields == null) return null;
        String id = fields.get("command_id");
        String type = fields.get("type");
        String replyTo = fields.get("reply_to");
        if (id == null || type == null || replyTo == null) return null;
        long timeout = number(fields.get("timeout_ms"), 10_000);
        // Collector 가 이미 자르지만, 잘못 온 값으로 JVM 을 여러 번 멈추지 않게 여기서도 자른다
        int count = (int) Math.max(1, Math.min(MAX_COUNT, number(fields.get("count"), 1)));
        long interval = Math.max(0, Math.min(MAX_INTERVAL_MILLIS, number(fields.get("interval_ms"), 0)));
        return new Command(id, type, replyTo, timeout, count, interval);
    }

    private static long number(String value, long fallback) {
        if (value == null) return fallback;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
