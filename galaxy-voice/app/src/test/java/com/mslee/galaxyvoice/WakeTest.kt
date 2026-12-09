package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.FakeLlm.Companion.say
import com.mslee.galaxyvoice.core.agent.CommandRunner
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.voice.WakeDetector
import com.mslee.galaxyvoice.core.voice.WakeMatcher
import com.mslee.galaxyvoice.core.voice.WakeSensitivity
import com.mslee.galaxyvoice.data.ModelStore
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** 받아 적은 글이 "갤럭시"로 시작하는지 가리는 규칙. 보기는 실제 모델이 합성 음성을 받아 적은 결과에서 골랐다. */
class WakeMatcherTest {
    private val normal = WakeMatcher()

    @Test
    fun `갤럭시로 시작하면 뒷말과 함께 알아듣는다`() {
        assertEquals(WakeMatcher.Hit("갤럭시", "", 0), normal.match("갤럭시"))
        assertEquals("카톡 열어줘", normal.match("갤럭시 카톡 열어줘.")!!.rest)
        assertEquals("지금 몇 시야", normal.match("갤럭시? 지금 몇 시야?")!!.rest)
        assertEquals("", normal.match("갤럭시야.")!!.rest)
        assertEquals("그만", normal.match("갤럭시, 그만")!!.rest)
    }

    @Test
    fun `작은 인식기가 비슷한 소리로 적은 것도 받아 준다`() {
        for (text in listOf("켈럭시", "킬럭시", "켈록시 그만", "켈록시아", "헬럭시 다음 거", "겔럭시", "갤록시")) {
            assertNotNull(text, normal.match(text))
        }
        assertEquals("그만", normal.match("켈록시 그만")!!.rest)
    }

    @Test
    fun `둘로 나뉘거나 뒷말이 붙어 적힌 것도 알아듣는다`() {
        assertEquals("음악 틀어", normal.match("갤럭 시 음악 틀어")!!.rest)
        assertEquals("카톡 열어줘", normal.match("갤럭시카톡 열어줘")!!.rest)
    }

    @Test
    fun `소리가 가까운 다른 말에는 깨어나지 않는다`() {
        val others = listOf(
            "갤러리 열어서 사진 좀 보여줘.", "갤러리아 백화점 앞에서 만나", "갤러리야 백화점 앞에서 만나.", "갤럽 조사 결과가 나왔습니다.",
            "객석이 꽉 찼습니다.", "계약식이 언제였지?", "택시 타고 갈까", "결혼식 끝나고 같이 식사하러 가요.", "혹시 지금 몇 시야?",
            "역시", "플럭스 볼륨 올려줘.", "럭셔리한 호텔이었어.", "오늘 날씨가 정말 좋네요.", "개그 프로그램 봤어.", "",
        )
        for (sensitivity in WakeSensitivity.entries) {
            val matcher = WakeMatcher(sensitivity)
            for (text in others) assertNull("$sensitivity: $text", matcher.match(text))
        }
    }

    @Test
    fun `말 중간의 갤럭시에는 깨어나지 않는다`() {
        assertNull(normal.match("저기 갤럭시 음악 틀어줘."))
        assertNull(normal.match("나 이번에 갤럭시 새로 샀어."))
    }

    @Test
    fun `엄격하게 하면 덜 받아 주고 느슨하게 하면 더 받아 준다`() {
        assertNull(WakeMatcher(WakeSensitivity.STRICT).match("킬럭시"))
        assertNotNull(WakeMatcher(WakeSensitivity.STRICT).match("겔럭시"))
        assertNull(normal.match("켄럭시"))
        assertNotNull(WakeMatcher(WakeSensitivity.LOOSE).match("켄럭시"))
    }

    @Test
    fun `사용자가 더한 말은 거의 똑같이 들렸을 때만 인정한다`() {
        val matcher = WakeMatcher(extraNames = listOf("개혁씨", "가", "아주아주긴말입니다"))
        assertEquals("음악 틀어", matcher.match("개혁씨 음악 틀어")!!.rest)
        assertNotNull(matcher.match("개혁 씨"))
        assertNull(matcher.match("개학식"))
        assertNull(matcher.match("가"))
    }
}

/** 소리 조각을 받아 호출어를 가려내는 흐름. 말소리 여부와 받아 적기는 가짜로 넣는다. */
class WakeDetectorTest {
    private val heard = ArrayList<Pair<String, Boolean>>()
    private val lengths = ArrayList<Int>()
    private val answers = ArrayDeque<String>()
    private val detector = WakeDetector(
        transcribe = { samples ->
            lengths += samples.size / WakeDetector.FRAME
            answers.removeFirstOrNull() ?: ""
        },
        matcher = { WakeMatcher() },
        onHeard = { text, matched -> heard += text to matched },
    )
    private val frame = FloatArray(WakeDetector.FRAME)

    /** 조각을 [count]개 넣고, 그 사이에 깨어났으면 돌려준다. */
    private fun feed(count: Int, speech: Boolean): WakeDetector.Wake? {
        var wake: WakeDetector.Wake? = null
        repeat(count) { detector.feed(frame, speech)?.let { wake = it } }
        return wake
    }

    @Test
    fun `이름만 부르면 잠깐 기다렸다가 뒷말 없이 깨어난다`() {
        answers += "갤럭시"
        feed(30, false)
        assertNull(feed(25, true))
        // 말이 끝난 것으로 보는 0.5초 + 뒷말을 기다리는 0.4초
        assertNull(feed(20, false))
        val wake = feed(15, false)
        assertEquals(WakeDetector.Wake("갤럭시", "", "갤럭시"), wake)
        assertEquals(listOf("갤럭시" to true), heard)
    }

    @Test
    fun `짧게 이어 말하면 한 번에 받아 적어 뒷말을 넘긴다`() {
        answers += "갤럭시 다음 곡"
        feed(30, false)
        feed(40, true)
        val wake = feed(20, false)
        assertEquals("다음 곡", wake!!.rest)
        assertEquals(1, lengths.size)
    }

    @Test
    fun `이름을 부르고 조금 쉬었다 말해도 그 말까지 받는다`() {
        answers += listOf("갤럭시", "카톡 열어줘.")
        feed(30, false)
        feed(25, true)
        assertNull(feed(22, false)) // 이름을 알아듣고 뒷말을 기다리는 중
        assertNull(feed(40, true))
        val wake = feed(25, false)
        assertEquals(WakeDetector.Wake("갤럭시", "카톡 열어줘", "갤럭시 카톡 열어줘."), wake)
    }

    @Test
    fun `긴 말은 앞부분만 먼저 받아 적고 호출어면 끝까지 모은다`() {
        answers += listOf("갤럭시 유튜브에서", "갤럭시 유튜브에서 뉴스 틀어줘")
        feed(30, false)
        assertNull(feed(150, true))
        val wake = feed(25, false)
        assertEquals("유튜브에서 뉴스 틀어줘", wake!!.rest)
        assertEquals(2, lengths.size)
        assertTrue("앞부분은 2.2초쯤만 받아 적는다", lengths[0] in 60..75)
        assertTrue(lengths[1] > 150)
    }

    @Test
    fun `호출어로 시작하지 않는 긴 말은 한 번만 받아 적고 끝날 때까지 흘려보낸다`() {
        answers += "오늘 회의는 세 시에"
        feed(30, false)
        assertNull(feed(400, true))
        assertNull(feed(30, false))
        assertEquals(1, lengths.size)
        // 조용해진 뒤의 새 말은 다시 듣는다.
        answers += "갤럭시 그만"
        feed(30, true)
        assertEquals("그만", feed(20, false)!!.rest)
    }

    @Test
    fun `다른 말과 아주 짧은 소리에는 깨어나지 않는다`() {
        answers += "갤러리 열어줘"
        feed(30, false)
        feed(30, true)
        assertNull(feed(40, false))
        assertEquals(listOf("갤러리 열어줘" to false), heard)
        // 딸깍 소리처럼 짧은 것은 받아 적지도 않는다.
        feed(2, true)
        assertNull(feed(40, false))
        assertEquals(1, lengths.size)
    }

    @Test
    fun `말이 바로 이어져도 다음 말의 첫머리를 잃지 않는다`() {
        answers += listOf("음", "갤럭시")
        feed(30, false)
        feed(10, true)
        feed(16, false) // 앞의 말이 끝남
        feed(20, true)
        feed(40, false)
        // 둘째 말에는 바로 앞의 조용한 조각들이 붙는다(말소리 감지가 늦게 알려 주는 만큼).
        assertTrue(lengths[1] > 20 + 6)
    }
}

/** 인식 모델 내려받기: 이어 받기, 검증, 실패 처리. */
class ModelStoreTest {
    @get:Rule
    val temp = TemporaryFolder()
    private val server = MockWebServer()
    private val small = ByteArray(1000) { (it % 7).toByte() }
    private val big = ByteArray(300_000) { (it % 251).toByte() }

    @After
    fun tearDown() = server.shutdown()

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun store(dir: File, bigHash: String = sha(big)) = ModelStore(
        dir,
        server.url("/m/").toString(),
        listOf(ModelStore.Item("small.txt", small.size.toLong(), sha(small)), ModelStore.Item("big.bin", big.size.toLong(), bigHash)),
    )

    private fun serve(cutBigOnce: Boolean = false) {
        var cut = cutBigOnce
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = if (request.path!!.endsWith("small.txt")) small else big
                val from = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                if (from != null) {
                    return MockResponse().setResponseCode(206).setBody(Buffer().write(body, from, body.size - from))
                }
                if (body === big && cut) {
                    cut = false
                    // 절반만 보내고 끊는다.
                    return MockResponse().setBody(Buffer().write(body, 0, body.size / 2))
                        .setHeader("Content-Length", body.size).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                }
                return MockResponse().setBody(Buffer().write(body))
            }
        }
    }

    @Test
    fun `내려받아 검증하면 준비된다`() {
        serve()
        val dir = temp.newFolder()
        val store = store(dir)
        assertFalse(store.ready)
        var last = 0L
        store.download({ done, total ->
            assertTrue(done >= last && done <= total)
            last = done
        })
        assertTrue(store.ready)
        assertEquals(store.totalBytes, last)
        assertTrue(File(store.path("big.bin")).readBytes().contentEquals(big))
        // 다시 불러도 이미 받은 파일은 다시 받지 않는다.
        val before = server.requestCount
        store.download()
        assertEquals(before, server.requestCount)
    }

    @Test
    fun `중간에 끊기면 받은 데부터 이어 받는다`() {
        serve(cutBigOnce = true)
        val store = store(temp.newFolder())
        store.download()
        assertTrue(store.ready)
        assertTrue(File(store.path("big.bin")).readBytes().contentEquals(big))
        val ranges = (1..server.requestCount).mapNotNull { server.takeRequest().getHeader("Range") }
        assertEquals(listOf("bytes=${big.size / 2}-"), ranges)
    }

    @Test
    fun `원본과 다른 파일은 쓰지 않는다`() {
        serve()
        val store = store(temp.newFolder(), bigHash = "0".repeat(64))
        try {
            store.download()
            fail("검증에 실패해야 한다")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("원본과 다릅니다"))
        }
        assertFalse(store.ready)
        assertFalse(File(store.path("big.bin")).exists())
    }

    @Test
    fun `멈추라고 하면 그만두고 지우면 처음으로 돌아간다`() {
        serve()
        val dir = temp.newFolder()
        val store = store(dir)
        try {
            store.download(cancelled = { true })
            fail("멈춰야 한다")
        } catch (e: IOException) {
            assertEquals(ModelStore.CANCELLED, e.message)
        }
        assertFalse(store.ready)
        store.download()
        assertTrue(store.ready)
        store.invalidate()
        assertFalse(store.ready)
        store.delete()
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test
    fun `빈 응답이 계속되면 요청을 멈추고 다시 받을 수 있다`() {
        repeat(4) { server.enqueue(MockResponse().setBody("")) }
        server.enqueue(MockResponse().setBody(Buffer().write(small)))
        server.enqueue(MockResponse().setBody(Buffer().write(big)))
        val store = store(temp.newFolder())
        try {
            store.download()
            fail("진행 없는 다운로드는 끝나야 한다")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("끝까지"))
        }
        assertFalse(store.ready)
        assertEquals(4, server.requestCount)
        store.download()
        assertTrue(store.ready)
    }

    @Test
    fun `서버가 없다고 하면 몇 번 해 보고 알린다`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
        }
        try {
            ModelStore(temp.newFolder(), server.url("/m/").toString(), listOf(ModelStore.Item("a", 10, "x"))).download()
            fail("실패해야 한다")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("404"))
        }
    }
}

/** 호출어 뒤에 이어 말한 명령(작은 인식기가 받아 적은 것)을 Claude에게 넘기는 방식. */
class WakeCommandTest {
    private val home = mapOf("home" to screenOf("launcher", "홈", button("앱스")))

    @Test
    fun `호출어로 들은 말이라고 알려 주고 시킨 말이 아니면 조용히 넘긴다`() = runTest {
        val llm = FakeLlm(listOf(say("(무시)")))
        val record = CommandRunner(FakePhone(home, "home", TEST_APPS), FakeUser(), SafetyPolicy(), { llm })
            .run("새로 샀어", byWake = true)
        assertTrue(record.ignored)
        assertEquals("", record.spoken)
        assertTrue(llm.userMessages[0].contains("[호출어로 들은 말]"))
        assertTrue(llm.system.contains("[호출어로 들은 말]"))
    }

    @Test
    fun `버튼으로 시킨 말에는 호출어 표시를 붙이지 않는다`() = runTest {
        val llm = FakeLlm(listOf(say("네.")))
        CommandRunner(FakePhone(home, "home", TEST_APPS), FakeUser(), SafetyPolicy(), { llm }).run("이거 뭐야")
        assertFalse(llm.userMessages[0].contains("[호출어로 들은 말]"))
    }
}
