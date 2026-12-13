package com.monimo.shop.agentextension

import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.lang.management.ManagementFactory
import java.lang.management.ThreadMXBean
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 가짜 Collector(JDK HttpServer)를 세워 한 번 묻기(pollOnce)가 응답 코드마다 맞게 움직이는지 본다.
 * 에이전트 없이 돌므로 suppressInstrumentation 은 아무 일도 안 한다 (스팬 0건은 compose E2E 시험에서 본다).
 */
class CommandPollerTest : BehaviorSpec({
    data class Received(val method: String, val path: String, val token: String?, val body: String)

    class FakeCollector(private val pollStatus: Int, private val pollBody: String = "", private val resultStatuses: List<Int> = listOf(200)) {
        val received = CopyOnWriteArrayList<Received>()
        private val resultCalls = AtomicInteger()
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/agent/commands") { ex ->
                val body = ex.requestBody.readAllBytes().decodeToString()
                received += Received(ex.requestMethod, ex.requestURI.toString(), ex.requestHeaders.getFirst(CommandPoller.TOKEN_HEADER), body)
                val (status, out) = if (ex.requestMethod == "GET") {
                    pollStatus to pollBody
                } else {
                    resultStatuses[minOf(resultCalls.getAndIncrement(), resultStatuses.size - 1)] to ""
                }
                val bytes = out.toByteArray()
                ex.sendResponseHeaders(status, if (status == 204 || bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty() && status != 204) ex.responseBody.use { it.write(bytes) }
                ex.close()
            }
            start()
        }
        val url get() = "http://127.0.0.1:${server.address.port}"
        fun stop() = server.stop(0)
    }

    fun poller(collector: FakeCollector, dumper: ThreadDumper = ThreadDumper()) = CommandPoller(
        ExtensionConfig(collector.url, "t0ken", "shop-order", "shop-order-local-1"),
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
        dumper,
    )

    /** reply 로 회신하는 명령을 주는 가짜 Collector 를 세워 한 번 묻고, reply 가 받은 결과 본문을 돌려준다 */
    fun pollWith(command: String, dumper: ThreadDumper = ThreadDumper()): String {
        val reply = FakeCollector(200, "")
        val collector = FakeCollector(200, command.replace("REPLY", reply.url))
        poller(collector, dumper).pollOnce()
        reply.stop(); collector.stop()
        return reply.received.single { it.method == "POST" }.body
    }

    /** n 번째(1부터) dumpAllThreads 에서 실패하는 ThreadMXBean. 나머지는 이 JVM 의 진짜 값을 준다 */
    fun failingAt(n: Int): ThreadMXBean {
        val real = ManagementFactory.getThreadMXBean()
        val calls = AtomicInteger()
        return Proxy.newProxyInstance(ThreadMXBean::class.java.classLoader, arrayOf(ThreadMXBean::class.java)) { _, method, args ->
            if (method.name == "dumpAllThreads" && calls.incrementAndGet() == n) throw OutOfMemoryError("덤프 글을 만들 메모리가 없다")
            try {
                method.invoke(real, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as ThreadMXBean
    }

    fun seqCount(body: String) = Regex("\"seq\":").findAll(body).count()

    Given("한 번 묻기") {
        When("Collector 가 204(명령 없음)를 주면") {
            val c = FakeCollector(204)
            val ok = poller(c).pollOnce()
            c.stop()
            Then("정상이고, 토큰 헤더와 service · instance 를 붙여 물었다") {
                ok shouldBe true
                c.received.single().path shouldBe "/agent/commands?service=shop-order&instance=shop-order-local-1"
                c.received.single().token shouldBe "t0ken"
            }
        }
        When("Collector 가 THREAD_DUMP 명령을 주면") {
            val c = FakeCollector(200, "")
            val cmd = """{"command_id":"c-42","type":"THREAD_DUMP","reply_to":"REPLY","timeout_ms":10000}"""
            val c2 = FakeCollector(200, cmd.replace("REPLY", c.url))
            val ok = poller(c2).pollOnce()
            c.stop(); c2.stop()
            Then("덤프를 떠서 reply_to 의 /agent/commands/{id}/result 로 보낸다") {
                ok shouldBe true
                val post = c.received.single { it.method == "POST" }
                post.path shouldBe "/agent/commands/c-42/result"
                post.token shouldBe "t0ken"
                post.body shouldContain "\"service\":\"shop-order\""
                post.body shouldContain "\"instance\":\"shop-order-local-1\""
                post.body shouldContain "\"format\":\"jstack\""
                post.body shouldContain "\\tat "
            }
        }
        When("3장 · 100ms 간격 묶음 명령을 주면") {
            val started = System.nanoTime()
            val body = pollWith("""{"command_id":"c-43","type":"THREAD_DUMP","reply_to":"REPLY","timeout_ms":10000,"count":3,"interval_ms":100}""")
            val tookMs = (System.nanoTime() - started) / 1_000_000
            Then("세 장을 간격대로 떠서 dumps 에 seq 순으로 한 번에 보낸다") {
                seqCount(body) shouldBe 3
                body shouldContain "\"seq\":1"
                body shouldContain "\"seq\":3"
                (tookMs >= 200) shouldBe true
            }
            Then("맨 위에는 첫 장 값도 둔다 (묶음 이전 API server 용)") {
                body shouldContain "\"format\":\"jstack\",\"taken_at\":"
            }
        }
        When("묶음의 두 번째 장에서 실패하면") {
            val dumper = ThreadDumper(failingAt(2), java.time.Clock.systemUTC())
            val body = pollWith("""{"command_id":"c-44","type":"THREAD_DUMP","reply_to":"REPLY","timeout_ms":10000,"count":3,"interval_ms":10}""", dumper)
            Then("뜬 첫 장만 보낸다") {
                seqCount(body) shouldBe 1
            }
        }
        When("THREAD_DUMP 가 아닌 명령이면") {
            val c = FakeCollector(200, """{"command_id":"c-1","type":"SHUTDOWN","reply_to":"http://127.0.0.1:1"}""")
            val ok = poller(c).pollOnce()
            c.stop()
            Then("무시한다 (아무것도 보내지 않는다)") {
                ok shouldBe true
                c.received.count { it.method == "POST" } shouldBe 0
            }
        }
        When("주소가 Collector 가 아닌 곳이라 200 HTML 을 주면") {
            val c = FakeCollector(200, "<html>gateway</html>")
            val ok = poller(c).pollOnce()
            c.stop()
            Then("곧바로 다시 묻지 않고 백오프한다 (고속 루프 방지)") { ok shouldBe false }
        }
        When("Collector 가 409 를 주면 (같은 이름표의 다른 JVM 이 폴링 중)") {
            val c = FakeCollector(409)
            val ok = poller(c).pollOnce()
            c.stop()
            Then("백오프한다 (서로 밀어내는 고속 루프 방지)") { ok shouldBe false }
        }
        When("Collector 가 401 을 주면 (토큰 틀림)") {
            val c = FakeCollector(401)
            val ok = poller(c).pollOnce()
            c.stop()
            Then("백오프가 필요하다고 알린다") { ok shouldBe false }
        }
    }

    Given("결과 보내기") {
        When("회신 주소가 두 번 500 뒤 200 을 주면") {
            val reply = FakeCollector(204, resultStatuses = listOf(500, 500, 200))
            val p = poller(reply)
            p.sendResult(Command("c-7", "THREAD_DUMP", reply.url, 10_000), listOf(ThreadDumper().dump()))
            reply.stop()
            Then("1초 간격으로 세 번까지 보내 성공한다") {
                reply.received.count { it.method == "POST" } shouldBe 3
            }
        }
        When("회신 주소가 404 를 주면 (이미 끝난 명령)") {
            val reply = FakeCollector(204, resultStatuses = listOf(404))
            poller(reply).sendResult(Command("c-8", "THREAD_DUMP", reply.url, 10_000), listOf(ThreadDumper().dump()))
            reply.stop()
            Then("다시 보내지 않는다") {
                reply.received.count { it.method == "POST" } shouldBe 1
            }
        }
    }
})
