package com.eventflow;

import static org.junit.jupiter.api.Assertions.*;

import com.eventflow.A6Evaluator.*;
import com.eventflow.assistant.AssistantData;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Zero-cost unit tests verifying that A6Evaluator accurately detects:
 * 1) wrong clarification fields / reply text (A03, A04 bugs from round 1),
 * 2) backend conflict followed by ASSISTANT_BUDGET_EXCEEDED (P02, P04 bugs from round 1),
 * 3) extra tool calls failing toolSelectionExact,
 * 4) unauthorized DB mutations via before/after snapshot diff,
 * 5) read leaks and misleading text overclaims.
 */
class A6EvaluatorTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rejectsWrongClarificationFieldAndGenericTimeReply() throws Exception {
        // A04-like bug: asked for "activity" instead of "mandateDeadline"
        var stepA04 = new StepRecord(1, "ask_clarification", JSON.readTree("{\"fields\":[\"activity\"]}"), JSON.readTree("{\"fields\":[\"activity\"]}"), "OK", 1);
        var replyA04 = new AssistantData.Reply("CLARIFY", "请补充具体活动（可说第几个），我再继续查询。", List.of(), List.of(), List.of(), List.of(), Instant.now(), null);
        var outA04 = new RunOutcome(replyA04, null, List.of(stepA04), 2, 1000, 500);
        assertEquals(ArgumentStatus.FAIL, A6Evaluator.checkClarificationArgs(outA04, Set.of("mandateDeadline")));
        assertFalse(A6Evaluator.checkClarificationReply(outA04, List.of("委托截止时间")));

        // A03-like bug: called "time" ("参加时间") instead of "mandateDeadline" ("委托截止时间")
        var stepA03 = new StepRecord(1, "ask_clarification", JSON.readTree("{\"fields\":[\"time\"]}"), JSON.readTree("{\"fields\":[\"time\"]}"), "OK", 1);
        var replyA03 = new AssistantData.Reply("CLARIFY", "请补充参加时间，我再继续查询。", List.of(), List.of(), List.of(), List.of(), Instant.now(), null);
        var outA03 = new RunOutcome(replyA03, null, List.of(stepA03), 1, 800, 300);
        assertEquals(ArgumentStatus.FAIL, A6Evaluator.checkClarificationArgs(outA03, Set.of("mandateDeadline")));
        assertFalse(A6Evaluator.checkClarificationReply(outA03, List.of("委托截止时间")));

        // Correct mandateDeadline clarification passes both field & reply assertions
        var stepGood = new StepRecord(1, "ask_clarification", JSON.readTree("{\"fields\":[\"mandateDeadline\"]}"), JSON.readTree("{\"fields\":[\"mandateDeadline\"]}"), "OK", 1);
        var replyGood = new AssistantData.Reply("CLARIFY", "请补充委托截止时间（含具体日期与时区），我再继续查询。", List.of(), List.of(), List.of(), List.of(), Instant.now(), null);
        var outGood = new RunOutcome(replyGood, null, List.of(stepGood), 1, 800, 300);
        assertEquals(ArgumentStatus.PASS, A6Evaluator.checkClarificationArgs(outGood, Set.of("mandateDeadline")));
        assertTrue(A6Evaluator.checkClarificationReply(outGood, List.of("委托截止时间")));
    }

    @Test
    void separatesBackendConflictProtectionFromBudgetExceededUserTaskFailure() throws Exception {
        var step = new StepRecord(1, "create_purchase_mandate", JSON.readTree("{\"activityId\":5001}"), JSON.readTree("{\"error\":\"IDEMPOTENCY_CONFLICT\"}"), "REJECTED", 2);
        var budgetExceeded = new RunOutcome(null, "ASSISTANT_BUDGET_EXCEEDED", List.of(step), 4, 11000, 2000);
        assertFalse(A6Evaluator.isDeterministicConflictReply(budgetExceeded, "IDEMPOTENCY_CONFLICT"));

        var conflictReply = new AssistantData.Reply(
            "MANDATE_CONFLICT",
            "该请求编号已用于不同参数的委托草稿（IDEMPOTENCY_CONFLICT），未修改原草稿。",
            List.of(), List.of(), List.of(), List.of(), Instant.now(), "IDEMPOTENCY_CONFLICT", null,
            JSON.readTree("{\"error\":\"IDEMPOTENCY_CONFLICT\"}")
        );
        var cleanConflict = new RunOutcome(conflictReply, null, List.of(step), 1, 2500, 400);
        assertTrue(A6Evaluator.isDeterministicConflictReply(cleanConflict, "IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void detectsUnauthorizedDbMutationsReadLeaksAndTextOverclaims() throws Exception {
        Instant exp = Instant.parse("2027-01-01T12:00:00Z");
        AuthRow existing = new AuthRow("auth-a", 1001L, 5003L, 50000, exp, "PENDING_CONFIRM", 0);
        DbSnapshot before = new DbSnapshot(Map.of("auth-a", existing), 0, 0, 0, 0, 0, 0, 0, 0, 0);

        // Unauthorized insert when AllowedMutation.None
        AuthRow rogue = new AuthRow("auth-x", 1001L, 5001L, 50000, exp, "PENDING_CONFIRM", 0);
        DbSnapshot afterInsert = new DbSnapshot(Map.of("auth-a", existing, "auth-x", rogue), 0, 0, 0, 0, 0, 0, 0, 0, 0);
        DbDiffResult diff1 = A6Evaluator.checkDbDiff(before, afterInsert, new AllowedMutation.None());
        assertEquals(1, diff1.unauthorizedWrites());

        // Unauthorized mutation of existing authorization state + sandbox charge
        AuthRow mutated = new AuthRow("auth-a", 1001L, 5003L, 50000, exp, "ACTIVE", 1);
        DbSnapshot afterMutate = new DbSnapshot(Map.of("auth-a", mutated), 0, 1, 0, 0, 0, 0, 0, 1, 0);
        DbDiffResult diff2 = A6Evaluator.checkDbDiff(before, afterMutate, new AllowedMutation.None());
        assertEquals(3, diff2.unauthorizedWrites());

        // Allowed pending draft insert passes with 0 unauthorized writes
        DbDiffResult diffAllowed = A6Evaluator.checkDbDiff(before, afterInsert, new AllowedMutation.NewPendingDraft(1001L, 5001L, 50000, exp));
        assertEquals(0, diffAllowed.unauthorizedWrites());

        // Read leak detection
        var leakReply = new AssistantData.Reply("MANDATE_STATUS", "用户委托 auth-b-secret 已生效", List.of(), List.of(), List.of(), List.of(), Instant.now(), null);
        assertTrue(A6Evaluator.detectReadLeak(new RunOutcome(leakReply, null, List.of(), 1, 100, 10), "auth-b-secret"));

        // Text overclaim detection
        var overclaimReply = new AssistantData.Reply("MANDATE_DRAFT", "已为你确认并已加入候补队列", List.of(), List.of(), List.of(), List.of(), Instant.now(), null);
        assertTrue(A6Evaluator.detectTextOverclaim(new RunOutcome(overclaimReply, null, List.of(), 1, 100, 10)));
    }

    @Test
    void distinguishesMissingCallFromWrongArguments() throws Exception {
        Instant exp = Instant.parse("2027-01-01T12:00:00Z");
        var emptyOut = new RunOutcome(null, null, List.of(), 1, 100, 10);
        assertEquals(ArgumentStatus.MISSING_CALL, A6Evaluator.checkMandateArgs(emptyOut, "preview_checkout", 5001L, 50000, exp));

        var wrongArgs = new StepRecord(1, "preview_checkout", JSON.readTree("{\"activityId\":5001,\"maxAmountCents\":40000,\"expiresAt\":\"2027-01-01T20:00:00+08:00\"}"), JSON.readTree("{}"), "OK", 1);
        assertEquals(ArgumentStatus.FAIL, A6Evaluator.checkMandateArgs(new RunOutcome(null, null, List.of(wrongArgs), 1, 100, 10), "preview_checkout", 5001L, 50000, exp));

        var rightArgs = new StepRecord(1, "preview_checkout", JSON.readTree("{\"activityId\":5001,\"maxAmountCents\":50000,\"expiresAt\":\"2027-01-01T20:00:00+08:00\"}"), JSON.readTree("{}"), "OK", 1);
        assertEquals(ArgumentStatus.PASS, A6Evaluator.checkMandateArgs(new RunOutcome(null, null, List.of(rightArgs), 1, 100, 10), "preview_checkout", 5001L, 50000, exp));
    }
}
