package com.supernova.agent

import android.provider.Telephony.Sms
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SmsQueryTest {
    private val query = ToolCall(DeviceTool.SMS_SEARCH)
    private val count = ToolCall(DeviceTool.SMS_COUNT)
    private val start = "2026-06-01T00:00".localMillis()
    private val end = "2026-07-01T00:00".localMillis()
    private val incoming = SmsRow(start, Sms.MESSAGE_TYPE_INBOX, false, "010-1234-5678", "택배 도착 예정")
    private val read = incoming.copy(read = true, body = "병원 예약 안내")
    private val sent = incoming.copy(type = Sms.MESSAGE_TYPE_SENT, read = true, body = "내일 만나요")
    private val rows = sequenceOf(incoming, read, sent, sent.copy(type = Sms.MESSAGE_TYPE_DRAFT),
        sent.copy(type = Sms.MESSAGE_TYPE_FAILED), sent.copy(type = Sms.MESSAGE_TYPE_OUTBOX))
    private fun parse(call: ToolCall) = checkNotNull(SmsQuery.parse(call))

    @Test fun onlyTheAgentRequestsReadOnlySms() {
        fun permissions(path: String) = Regex("""android\.permission\.[A-Z_]*SMS\b""")
            .findAll(File(path).readText()).map { it.value }.toSet()
        assertEquals(setOf("android.permission.READ_SMS"), permissions("src/main/AndroidManifest.xml"))
        assertTrue(permissions("../app/src/main/AndroidManifest.xml").isEmpty())
    }

    @Test fun inboxIsDefaultAndOtherMailboxesRequireExplicitSelection() {
        for ((folder, n) in mapOf("" to 2, "inbox" to 2, "unread" to 1, "sent" to 1, "both" to 3)) {
            val output = parse(query.copy(destination = folder)).results(rows)
            assertEquals(folder, n, output.getInt("count"))
            val item = output.getJSONArray("items").getJSONObject(0)
            assertEquals(if (folder == "sent") "sent" else "inbox", item.getString("direction"))
            assertEquals(folder == "sent", item.getBoolean("read"))
            assertEquals(localTimeString(start), item.getString("localTime"))
        }
        assertFalse(incoming.read)
    }

    @Test fun selectsOnlyTheRequestedTimeWindowAndBindsArguments() {
        val lookup = parse(query.copy(from = "2026-06-01", until = "2026-07-01T00:00", destination = "unread"))
        assertEquals(listOf("1", start.toString(), end.toString()), lookup.arguments)
        assertEquals("(type=?) AND read=0 AND date>=? AND date<?", lookup.selection)
        val window = sequenceOf(incoming.copy(time = end), incoming.copy(time = end - 1),
            incoming, incoming.copy(time = start - 1))
        assertEquals(2, lookup.results(window).getInt("count"))
        assertEquals(1, parse(query.copy(until = "2026-06-01")).results(window).getInt("count"))
        assertEquals(3, parse(query.copy(from = "2026-06-01")).results(window).getInt("count"))
    }

    @Test fun invalidInputsCannotTurnIntoALessRestrictedRead() {
        for (call in listOf(query.copy(from = "2026-02-30"), query.copy(until = "yesterday"),
            query.copy(from = "2026-03-01", until = "2026-03-01"), query.copy(destination = "removed"),
            query.copy(destination = "trash"), query.copy(item = "( - )"), query.copy(item = "+82"), query.copy(limit = 51),
            query.copy(query = "a".repeat(301)), ToolCall(DeviceTool.NOTIFICATIONS))) {
            assertNull(SmsQuery.parse(call))
        }
    }

    @Test fun matchesFormattedKoreanNumbersAndLiteralKeywordsWithoutSharingAddresses() {
        val phone = "+82 10 1234 5678"
        val filtered = parse(query.copy(item = phone, query = "택배"))
        val output = filtered.results(rows + incoming.copy(address = "010-0000-5678"))
        assertEquals(1, output.getInt("count"))
        assertEquals("5678", output.getJSONArray("items").getJSONObject(0).getString("numberEnding"))
        assertFalse(output.toString().contains("010-1234"))
        assertFalse(output.toString().contains(phone))
        assertEquals(0, parse(query.copy(item = "5678")).results(rows).getInt("count"))
        val literal = parse(query.copy(item = "Courier", query = "_50%"))
        assertEquals(1, literal.results(sequenceOf(incoming.copy(address = "COURIER", body = "sale_50%"),
            incoming.copy(address = "COURIER", body = "sale 50 percent"))).getInt("count"))
        assertEquals(0, parse(query.copy(query = "' OR 1=1 --")).results(rows).getInt("count"))
    }

    @Test fun countScansAllMatchesWithoutSharingAnyMessages() {
        val data = (1..120).asSequence().map { incoming.copy(time = start + it) }
        val output = parse(count.copy(query = "택배", limit = 1)).results(data)
        assertEquals(120, output.getInt("count"))
        assertFalse(output.getBoolean("truncated"))
        assertFalse(output.has("items"))
        for (field in listOf("택배", "5678", "localTime", "numberEnding")) assertFalse(output.toString().contains(field))
    }

    @Test fun filtersSensitiveMessagesBeforeTruncationButKeepsPayments() {
        val unsafe = listOf("인증번호 123456", "Your OTP is 123456", "Code: 123456", "비밀번호 재설정",
            "[Web발신]\n123456", "OTP번호 123456", "인 증 번 호 123456", "OTP123456",
            "112233", "123456" + "a".repeat(500) + " verification code")
        val safe = incoming.copy(body = "카드 1234 승인 12,300원 편의점")
        val output = parse(query).results(unsafe.asSequence().map { incoming.copy(body = it) } + safe)
        assertEquals(1, output.getInt("count"))
        assertFalse(output.toString().contains("123456"))
        assertEquals(safe.body, output.getJSONArray("items").getJSONObject(0).getString("text"))
    }

    @Test fun previewsStayNearTheMatchAndMarkPartialResults() {
        val body = "가".repeat(500) + "만남" + "나".repeat(500)
        val results = parse(query.copy(query = "만남", limit = 1)).results(sequenceOf(
            incoming.copy(body = body), incoming.copy(body = "다음 만남")))
        val item = results.getJSONArray("items").getJSONObject(0)
        assertTrue(item.getBoolean("textTruncated"))
        assertTrue(item.getString("text").contains("만남"))
        assertTrue(item.getString("text").length <= 360)
        assertTrue(results.getBoolean("truncated"))
        val many = parse(query.copy(limit = 50)).results(generateSequence { incoming.copy(body = body) })
        assertTrue(many.getBoolean("truncated"))
        assertTrue(many.toString().length < 10000)
        assertEquals(many.getInt("count"), many.getJSONArray("items").length())
        assertFalse(parse(query.copy(limit = 2)).results(rows).getBoolean("truncated"))
    }

    @Test fun everyModeRequiresApprovalAndTheLoopDoesNotEchoThePhoneNumber() = runBlocking {
        for (mode in ApprovalMode.entries) for (tool in listOf(DeviceTool.SMS_SEARCH, DeviceTool.SMS_COUNT)) {
            val options = AgentOptions(RunOptions(mode))
            val phone = "01012345678"
            var reviewed = false
            AgentLoop(options).run("문자 확인", null, { input ->
                assertFalse(input.contains(phone))
                val kind = if (reviewed) "none" else tool.key
                answer("ok").put("action", JSONObject().put("kind", kind).put("item", phone)
                    .put("destination", "inbox").put("from", "").put("until", "").put("query", "").put("limit", 1))
            }) { call, gate ->
                assertEquals(Gate.REVIEW, gate)
                assertEquals(phone, call.item)
                reviewed = true
                ToolOutput(parse(call).results(rows))
            }
            assertTrue(reviewed)
        }
    }
}
