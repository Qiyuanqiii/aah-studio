package dev.aah.lab

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

/** Deterministic fake for the same read/match/insert boundary used by DeviceCalendarTools. No device or network. */
class CalendarCreateRecoveryTest {
    private val args = Json.parseToJsonElement(
        """{"title":"Synthetic study","location":"Fixture only","date":"tomorrow","time":"09:00","duration_minutes":30}"""
    ).jsonObject
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val now = Clock.fixed(Instant.parse("2026-12-30T15:59:00Z"), shanghai)
    private val afterMidnight = Clock.fixed(Instant.parse("2026-12-30T16:01:00Z"), shanghai)
    private val op = operationId(CREATE_CALENDAR, args, null)
    private val base = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST, deviceAssistant = true,
        pending = mapOf(op to CREATE_CALENDAR)).withFacts(calendarProofKey(op) to CALENDAR_RESERVED)

    private fun plan(fields: JsonObject = args, clock: Clock = now, known: List<String> = emptyList()) =
        CalendarApprovalPlan.prepare(fields, clock, known)

    private class Provider {
        // A real UID need not be unique. Key by provider row number, not the opaque UID.
        val rows = mutableMapOf<Long, CalendarRow>()
        var writes = 0
        var dropAcknowledgement = false
        fun insert(id: String, details: DeviceCalendarEvent): Long {
            val rowId = 1000L + (++writes)
            rows[rowId] = CalendarRow(rowId, id, details, confirmed = true, deleted = false, timed = true, recurring = false,
                endZoneId = details.zone.id)
            if (dropAcknowledgement) error("provider committed but returned no acknowledgement")
            return rowId
        }
        fun create(approved: ApprovedCalendarCreate) = approved.execute(
            { details -> rows.values.filter { !it.deleted && it.details == details } },
            ::insert, { uid -> rows.values.filter { it.eventId == uid } })
        fun read(proof: CalendarEventProof) = proof.readVerified { uid -> rows.values.filter { it.eventId == uid } }
    }

    @Test fun realToolRejectionKeepsStableModelResponseAndDurablePresentationCode() = runBlocking {
        val folder = java.nio.file.Files.createTempDirectory("calendar-progress").toFile()
        val file = java.io.File(folder, "tasks.json")
        try {
            val store = StudioTaskStore(file)
            val scope = StudioTaskScope(TaskMode.CODE, null, "https://offline.invalid", "fixture")
            val run = base.copy(pending = emptyMap(), phase = RunPhase.ACTIVE, attempt = 1)
                .withFacts(calendarProofKey(op) to null)
            val waiting = StudioTaskExecution(store, store.start(StudioTaskRecord(scope, "calendar waiting", run = run)))
            waiting.waitForApproval(calendarCreatePrompt(run.proposeCalendar(args, now, emptyList())))
            val saved = requireNotNull(StudioTaskStore(file).load(scope, waiting.record.sessionId)?.run)
            assertEquals(RunPhase.WAITING, saved.phase)
            assertEquals(CALENDAR_APPROVAL_TITLE, saved.step)
            assertEquals(CALENDAR_APPROVAL_WAIT, saved.reason)
            assertEquals(CALENDAR_APPROVAL_WAIT, waiting.record.recoverRun(saved).reason)
            assertTrue(saved.pending.isEmpty() && saved.executed.isEmpty())
            val rejecting = StudioTaskExecution(store, store.start(StudioTaskRecord(scope, "calendar rejected", run = run)))
            val bad = JsonObject(args + ("title" to JsonPrimitive("sk-synthetic-secret")))
            var actionCalls = 0
            var ledgerReceipts = 0
            var mode = "created"
            val ledger = StudioToolLedger(rejecting, StudioDevelopment(rejecting), {}, { it }) { null }
            val outcomes = StudioMainToolResults(rejecting::recordRunnerLine) { name, fields, result ->
                ledgerReceipts++
                ledger.after(name, fields, result)
            }
            val fixture = extensionTool(CREATE_CALENDAR, "Offline fixture",
                properties = mapOf("title" to extensionType("string"), "location" to extensionType("string"),
                    "date" to extensionType("string"), "time" to extensionType("string"),
                    "duration_minutes" to extensionType("integer"))) {
                actionCalls++
                // Neither dispatched extension text nor the same exception after action entry
                // may acquire the trusted pre-dispatch classification.
                when (mode) {
                    "throws-after-dispatch" -> throw CalendarCredentialRejected()
                    "same-text-after-dispatch" -> throw java.io.IOException(CALENDAR_SENSITIVE_MODEL_MESSAGE)
                    else -> """{"status":"$mode"}"""
                }
            }
            val dispatch = EngineSession.projectWorkflowDispatch(TaskMode.CODE, object : SampleTools {},
                false, false, listOf(fixture), ProjectToolCoordinator().actor(), rejecting::recordRunnerLine,
                onToolResult = outcomes::report, restrictedTools = setOf(CREATE_CALENDAR),
                onCalendarRejectedBeforeDispatch = outcomes::calendarRejectedBeforeDispatch,
                authorize = { _, fields -> rejecting.record.run!!.proposeCalendar(fields, now, emptyList()) })
            val response = dispatch(CREATE_CALENDAR, bad)
            assertEquals(setOf("success", "contentItems"), response.keys)
            assertEquals(JsonPrimitive(false), response["success"])
            val receipt = (response.getValue("contentItems") as kotlinx.serialization.json.JsonArray)
                .single().jsonObject.getValue("text")
            assertEquals(JsonPrimitive(CALENDAR_SENSITIVE_MODEL_MESSAGE), receipt)
            val reopened = requireNotNull(StudioTaskStore(file).load(scope, rejecting.record.sessionId)?.run)
            assertEquals(CALENDAR_SENSITIVE_LOG, reopened.step)
            assertEquals("$CALENDAR_SENSITIVE_LOG\n", reopened.log)
            assertFalse(reopened.json().toString().contains("sk-synthetic-secret"))
            assertTrue(reopened.pending.isEmpty() && reopened.executed.isEmpty())
            assertEquals(0, actionCalls)
            assertEquals(0, ledgerReceipts)
            assertEquals(CALENDAR_BLOCKED_COMPLETION, outcomes.completion(null) { null })

            // Verified action followed by another blocked proposal is not an uncertain action.
            assertEquals(JsonPrimitive(true), dispatch(CREATE_CALENDAR, args)["success"])
            assertEquals(response, dispatch(CREATE_CALENDAR, bad))
            assertEquals(1, actionCalls)
            assertEquals(1, ledgerReceipts)
            assertEquals(CALENDAR_BLOCKED_COMPLETION, outcomes.completion(null) { null })

            // A genuine uncertain result followed by a rejection remains uncertain.
            mode = "unknown"
            dispatch(CREATE_CALENDAR, args)
            assertEquals("部分设备操作待核验", outcomes.completion(null) { null })
            assertEquals(response, dispatch(CREATE_CALENDAR, bad))
            assertEquals(2, actionCalls)
            assertEquals(2, ledgerReceipts)
            assertEquals("部分设备操作待核验", outcomes.completion(null) { null })
            assertEquals(CALENDAR_SENSITIVE_LOG, rejecting.record.run!!.step)

            // A dispatch that returned the same exception or text still reports normally.
            mode = "created"
            dispatch(CREATE_CALENDAR, args)
            assertEquals(CALENDAR_BLOCKED_COMPLETION, outcomes.completion(null) { null })
            mode = "throws-after-dispatch"
            assertEquals(response, dispatch(CREATE_CALENDAR, args))
            assertEquals("部分设备操作待核验", outcomes.completion(null) { null })
            mode = "same-text-after-dispatch"
            dispatch(CREATE_CALENDAR, args)
            assertEquals(5, actionCalls)
            assertEquals(5, ledgerReceipts)
            assertEquals("部分设备操作待核验", outcomes.completion(null) { null })
            assertTrue(rejecting.record.run!!.pending.isEmpty() && rejecting.record.run!!.executed.isEmpty())
        } finally { folder.deleteRecursively() }
    }

    @Test fun ordinaryAgendaAllowsTentativeButProofStillRequiresConfirmed() {
        val query = calendarAgendaQuery(42)
        assertEquals("calendar_id=? AND uid2445 LIKE ? AND (deleted=0 AND eventStatus IN (?,?))", query.selection)
        assertArrayEquals(arrayOf("42", "aah-calendar/%", "1", "0"), query.arguments)
        val provider = Provider()
        val event = plan().event
        val row = provider.create(ApprovedCalendarCreate(plan()) {}).row
        val tentative = row.copy(confirmed = false)
        assertFalse(tentative.matchesPlanShape)
        val proof = CalendarEventProof.of(row.eventId, event).withExpectedRow(row.rowId)
        assertNull(proof.readVerified { listOf(tentative) })
    }

    @Test fun lostReceiptAcrossShanghaiMidnightReconcilesOriginalOnceWithoutJanuaryWrite() = runBlocking {
        val plan = plan()
        val provider = Provider().apply { dropAcknowledgement = true }
        var run = base
        val approvals = CalendarCreateApprovals()
        approvals.allow(args, plan) { proof -> run = run.bindCalendarProof(op, proof) }
        assertThrows(TaskHold::class.java) { provider.create(approvals.take(args)) }
        assertEquals(1, provider.writes)
        // Reopening the durable run 2 minutes later: the live parser would now select January 1.
        assertEquals("2027-01-01", parseDeviceCalendarEvent(args, afterMidnight).start.atZone(shanghai).toLocalDate().toString())
        run = StudioRun.read(run.json())
        assertTrue(run.calendarViewProofs().isEmpty())
        val found = run.reconcileCalendarCreate(op) { provider.read(it) }
        assertTrue(found is CalendarRecovery.Verified)
        run = run.settleCalendarRecovery(op, requireNotNull(found))
        assertTrue(run.pending.isEmpty())
        assertTrue(op in run.executed)
        assertThrows(TaskHold::class.java) { run.proposeCalendar(args, afterMidnight, emptyList()) }
        assertEquals(plan.event, provider.read(run.calendarViewProofs().single())?.details)
        assertEquals(Instant.parse("2026-12-31T01:00:00Z"), provider.rows.values.single().details.start)
        assertEquals(Instant.parse("2026-12-31T01:30:00Z"), provider.rows.values.single().details.end)
        assertNull(run.reconcileCalendarCreate(op) { error("nothing pending anymore") })
        // Recovery of an unknown insert now also pins the actual observed numeric row.
        val recovered = provider.rows.values.single()
        provider.rows.clear()
        provider.rows[9090] = recovered.copy(rowId = 9090)
        assertEquals(CalendarViewState.UNAVAILABLE,
            viewOwnedCalendarEvent(run.calendarViewProofs().single(), true, provider::read) { error("replacement row") }.state)
        assertEquals(1, provider.writes)
    }

    @Test fun sameApprovedObjectSurvivesZoneChangeAndNeverDispatchedCrashRequiresNewApproval() = runBlocking {
        val plan = plan()
        val newZone = afterMidnight.withZone(ZoneId.of("America/Los_Angeles"))
        assertNotEquals(plan.event.start, parseDeviceCalendarEvent(args, newZone).start)
        val provider = Provider()
        val approvals = CalendarCreateApprovals()
        approvals.allow(args, plan) {}
        assertEquals(plan.event, provider.create(approvals.take(args)).row.details)
        assertThrows(ToolApprovalDenied::class.java) { approvals.take(args) }

        // Alternate crash before dispatch: marker survived, but approval capability did not.
        val recovered = StudioRun.read(base.json())
        val outcome = recovered.reconcileCalendarCreate(op) { error("must not touch provider") }
        assertEquals(CalendarRecovery.NEVER_DISPATCHED, outcome)
        val cleared = recovered.settleCalendarRecovery(op, requireNotNull(outcome))
        assertTrue(cleared.pending.isEmpty() && cleared.executed.isEmpty() && cleared.calendarViewProofs().isEmpty())
        assertEquals(parseDeviceCalendarEvent(args, newZone), cleared.proposeCalendar(args, newZone, emptyList()).event)
        assertThrows(ToolApprovalDenied::class.java) { CalendarCreateApprovals().take(args) }
        for (mode in ApprovalMode.entries) assertEquals(ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(mode, CREATE_CALENDAR, args))
    }

    @Test fun changedMissingUnreadableAndLegacyReceiptsNeverAuthorizeAWrite() = runBlocking {
        val plan = plan()
        val provider = Provider()
        lateinit var proof: CalendarEventProof
        val original = provider.create(ApprovedCalendarCreate(plan) { proof = it }).row
        val run = base.withFacts(calendarProofKey(op) to proof.encode())
        assertFalse(proof.encode().contains("Synthetic"))
        provider.rows[original.rowId] = original.copy(details = plan.event.copy(title = "changed"))
        assertNull(run.reconcileCalendarCreate(op) { provider.read(it) })
        provider.rows.clear()
        assertNull(run.reconcileCalendarCreate(op) { provider.read(it) })
        for (legacy in listOf(null, "", "unrecognised", "v1:23:no")) {
            assertNull(base.withFacts(calendarProofKey(op) to legacy).reconcileCalendarCreate(op) { error("untrusted binding") })
        }
        assertNull(run.copy(deviceAssistant = false).reconcileCalendarCreate(op) { error("not opted in") })
        assertNull(run.copy(testsOnly = true).reconcileCalendarCreate(op) { error("scope narrowed") })
        assertTrue(op in run.pending && run.calendarViewProofs().isEmpty())
        assertEquals(1, provider.writes)
    }

    @Test fun repeatedViewOrMissingHandlerGetsLocalResultAndNeverWrites() = runBlocking {
        val provider = Provider()
        lateinit var proof: CalendarEventProof
        val event = provider.create(ApprovedCalendarCreate(plan()) { proof = it }).row
        var handoffs = 0
        val local = viewOwnedCalendarEvent(proof, false, provider::read) { error("preview launched an app") }
        assertEquals(CalendarViewState.READ_BACK, local.state)
        repeat(2) {
            val fallback = viewOwnedCalendarEvent(proof, true, provider::read) { row ->
                assertEquals(event.rowId, row); handoffs++; false
            }
            assertEquals(CalendarViewResult(CalendarViewState.LOCAL_ONLY, event.details), fallback)
        }
        val opened = viewOwnedCalendarEvent(proof, true, provider::read) { row -> assertEquals(event.rowId, row); handoffs++; true }
        assertEquals(CalendarViewState.HANDED_OFF, opened.state)
        provider.rows.clear()
        assertEquals(CalendarViewState.UNAVAILABLE,
            viewOwnedCalendarEvent(proof, true, provider::read) { error("vanished target") }.state)
        assertEquals(CalendarViewState.UNAVAILABLE,
            viewOwnedCalendarEvent(proof, true, { throw SecurityException() }) { error("revoked target") }.state)
        assertEquals(3, handoffs)
        assertEquals(1, provider.writes)
    }

    @Test fun rejectsInvisiblePreviewReorderingAndStalePendingPlans() {
        val ambiguous = Json.parseToJsonElement("""{"title":"Study\u202e2027","date":"tomorrow","time":"09:00"}""").jsonObject
        assertThrows(IllegalArgumentException::class.java) { parseDeviceCalendarEvent(ambiguous, now) }
        assertThrows(TaskHold::class.java) { base.proposeCalendar(args, afterMidnight, emptyList()) }
    }

    @Test fun displayedAndWrittenTextAreIdenticalOrRejectedBeforeApproval() {
        val fields = JsonObject(args + mapOf(
            "title" to JsonPrimitive("Task-42"),
            "location" to JsonPrimitive("desk-review"),
        ))
        val ready = base.copy(pending = emptyMap())
        val prepared = ready.proposeCalendar(fields, now, listOf("fixture-local-key"))
        assertEquals(listOf("Task-42", "2026-12-31 09:00 +08:00 → 2026-12-31 09:30 +08:00 · Asia/Shanghai", "desk-review"),
            prepared.previewDetails())
        // The general log redactor is still conservative; only calendar validation distinguishes benign words.
        assertNotEquals("Task-42", redactTaskText("Task-42"))
        assertNotEquals("desk-review", redactTaskText("desk-review"))
        val provider = Provider()
        val approvals = CalendarCreateApprovals()
        approvals.allow(fields, prepared) {}
        val result = provider.create(approvals.take(fields)).row
        assertEquals(prepared.previewDetails().first(), result.details.title)
        assertEquals(prepared.previewDetails().last(), result.details.location)
        val suspicious = listOf("sk-synthetic", "Bearer SYNTHETIC-ONLY", "note fixture-local-key",
            "prefixsk-proj-fixtureA1B2C3D4E5F6G7H8I9J0K1L2M3", "中文sk-synthetic", "[credential]")
        for (field in listOf("title", "location")) for (value in suspicious) {
            val denied = JsonObject(fields + (field to JsonPrimitive(value)))
            val failure = assertThrows(CalendarCredentialRejected::class.java) {
                val candidate = ready.proposeCalendar(denied, now, listOf("fixture-local-key"))
                approvals.allow(denied, candidate) {}
                provider.create(approvals.take(denied))
            }
            assertEquals(CALENDAR_SENSITIVE_MODEL_MESSAGE, failure.message)
            assertThrows(ToolApprovalDenied::class.java) { approvals.take(denied) }
        }
        assertEquals(1, provider.writes)
    }

    @Test fun ordinaryBearerWordsAndLongHyphenatedTaskNamesAreNotCredentials() {
        val ready = base.copy(pending = emptyMap())
        val provider = Provider()
        val approvals = CalendarCreateApprovals()
        val ordinary = listOf("Pallbearer rehearsal", "Flagbearer rehearsal", "Task-release-readiness",
            "desk-configuration-review", "Task-session-cancellation-review")
        for ((index, title) in ordinary.withIndex()) {
            val location = ordinary[(index + 1) % ordinary.size]
            val fields = JsonObject(args + mapOf("title" to JsonPrimitive(title), "location" to JsonPrimitive(location)))
            val plan = ready.proposeCalendar(fields, now, listOf("fixture-local-key"))
            assertEquals(title, plan.previewDetails().first())
            assertEquals(location, plan.previewDetails().last())
            approvals.allow(fields, plan) {}
            val event = provider.create(approvals.take(fields)).row
            assertEquals(title, event.details.title)
            assertEquals(location, event.details.location)
        }
        assertEquals(ordinary.size, provider.writes)
        assertNotEquals("Pallbearer rehearsal", redactTaskText("Pallbearer rehearsal"))
    }

    @Test fun allDayOrRecurrenceMetadataAloneCannotReconcileReuseOrOpen() = runBlocking {
        val fields = JsonObject(args + mapOf("time" to JsonPrimitive("00:00"), "date" to JsonPrimitive("2026-12-31"),
            "duration_minutes" to JsonPrimitive(1440), "time_zone" to JsonPrimitive("UTC")))
        val exactPlan = plan(fields)
        val id = operationId(CREATE_CALENDAR, fields, null)
        val initial = base.copy(pending = mapOf(id to CREATE_CALENDAR))
            .withFacts(calendarProofKey(op) to null, calendarProofKey(id) to CALENDAR_RESERVED)
        for ((timed, recurring) in listOf(false to false, true to true)) {
            val provider = Provider()
            var pending = initial
            val original = provider.create(ApprovedCalendarCreate(exactPlan) { pending = pending.bindCalendarProof(id, it) }).row
            assertEquals(Instant.parse("2026-12-31T00:00:00Z"), original.details.start)
            assertEquals(Instant.parse("2027-01-01T00:00:00Z"), original.details.end)
            val proof = requireNotNull(CalendarEventProof.decode(pending.fact(calendarProofKey(id))))
            val changed = original.copy(timed = timed, recurring = recurring)
            assertEquals(original.details, changed.details)
            provider.rows[original.rowId] = changed
            val reopened = StudioRun.read(pending.json())
            assertNull(reopened.reconcileCalendarCreate(id, provider::read))
            assertTrue(id in reopened.pending)
            assertTrue(reopened.calendarViewProofs().isEmpty())
            assertEquals(CalendarViewState.UNAVAILABLE,
                viewOwnedCalendarEvent(proof, true, provider::read) { error("unsupported event shape") }.state)
            assertThrows(TaskHold::class.java) { provider.create(ApprovedCalendarCreate(exactPlan) {}) }
            assertEquals(1, provider.writes)
        }
    }

    @Test fun endTimezoneOnlyChangeCannotReconcileReuseOrHandOff() = runBlocking {
        val provider = Provider()
        val exact = plan()
        assertEquals("2026-12-31 09:00 +08:00 → 2026-12-31 09:30 +08:00 · Asia/Shanghai", exact.previewDetails()[1])
        var pending = base
        val original = provider.create(ApprovedCalendarCreate(exact) { pending = pending.bindCalendarProof(op, it) }).row
        val proof = requireNotNull(CalendarEventProof.decode(pending.fact(calendarProofKey(op))))
        val changed = original.copy(endZoneId = "America/Los_Angeles")
        assertEquals(original.details, changed.details) // All previous proof inputs are unchanged.
        assertEquals("2026-12-30T17:30-08:00",
            changed.details.end.atZone(ZoneId.of(requireNotNull(changed.endZoneId))).toOffsetDateTime().toString())
        val encodedBefore = proof.encode()
        provider.rows[original.rowId] = changed
        val reopened = StudioRun.read(pending.json())
        assertEquals(encodedBefore, reopened.fact(calendarProofKey(op)))
        assertNull(reopened.reconcileCalendarCreate(op, provider::read))
        assertTrue(op in reopened.pending)
        assertTrue(reopened.calendarViewProofs().isEmpty())
        assertEquals(CalendarViewState.UNAVAILABLE,
            viewOwnedCalendarEvent(proof, true, provider::read) { error("different end zone") }.state)
        assertThrows(TaskHold::class.java) { provider.create(ApprovedCalendarCreate(exact) {}) }
        assertEquals(1, provider.writes)
    }

    @Test fun unspecifiedAndIdenticalEndTimezoneRemainCompatibleWithExistingV2Receipt() = runBlocking {
        val provider = Provider()
        val exact = plan()
        var pending = base
        val original = provider.create(ApprovedCalendarCreate(exact) { pending = pending.bindCalendarProof(op, it) }).row
        val prior = requireNotNull(CalendarEventProof.decode(pending.fact(calendarProofKey(op))))
        assertTrue(prior.encode().startsWith("v2:"))
        for (endZone in listOf(null, "Asia/Shanghai")) {
            val row = original.copy(endZoneId = endZone)
            provider.rows[original.rowId] = row
            val reopened = StudioRun.read(pending.json())
            val recovered = reopened.reconcileCalendarCreate(op, provider::read)
            assertTrue(recovered is CalendarRecovery.Verified)
            val settled = reopened.settleCalendarRecovery(op, requireNotNull(recovered))
            assertTrue(settled.pending.isEmpty())
            assertEquals(prior, settled.calendarViewProofs().single())
            val handed = viewOwnedCalendarEvent(prior, true, provider::read) { id ->
                assertEquals(original.rowId, id); true
            }
            assertEquals(CalendarViewState.HANDED_OFF, handed.state)
            assertTrue(provider.create(ApprovedCalendarCreate(exact) {}).reused)
        }
        for (invalid in listOf("", "not-a-zone")) {
            provider.rows[original.rowId] = original.copy(endZoneId = invalid)
            assertNull(pending.reconcileCalendarCreate(op, provider::read))
            assertEquals(CalendarViewState.UNAVAILABLE,
                viewOwnedCalendarEvent(prior, true, provider::read) { error("invalid end zone") }.state)
        }
        assertEquals(1, provider.writes)
    }

    @Test fun mismatchedEndZoneAfterProviderInsertKeepsPendingWithoutRepeating() = runBlocking {
        val exact = plan()
        var pending = base
        var writes = 0
        lateinit var wrongZoneRow: CalendarRow
        assertThrows(TaskHold::class.java) {
            ApprovedCalendarCreate(exact) { pending = pending.bindCalendarProof(op, it) }.execute(
                { emptyList() },
                { id, event ->
                    writes++
                    wrongZoneRow = CalendarRow(41, id, event, confirmed = true, deleted = false,
                        timed = true, recurring = false, endZoneId = "America/Los_Angeles")
                    41L
                },
                { listOf(wrongZoneRow) })
        }
        val reopened = StudioRun.read(pending.json())
        assertNull(reopened.reconcileCalendarCreate(op) { it.readVerified { listOf(wrongZoneRow) } })
        assertTrue(op in reopened.pending && reopened.calendarViewProofs().isEmpty())
        assertEquals(1, writes)
    }

    @Test fun observedReuseRowConflictCannotReconcileDifferentRowAfterReopen() = runBlocking {
        val exact = plan()
        val candidate = CalendarRow(41, "00000000-0000-4000-8000-000000000041", exact.event,
            confirmed = true, deleted = false, timed = true, recurring = false, endZoneId = exact.event.zone.id)
        val replacement = candidate.copy(rowId = 42)
        var run = base
        var writes = 0
        assertThrows(TaskHold::class.java) {
            ApprovedCalendarCreate(exact) { run = run.bindCalendarProof(op, it) }.execute(
                { listOf(candidate) }, { _, _ -> writes++; 99 }, { listOf(replacement) })
        }
        val reopened = StudioRun.read(run.json())
        val binding = requireNotNull(CalendarEventProof.decode(reopened.fact(calendarProofKey(op))))
        assertEquals(candidate, binding.readVerified { listOf(candidate) })
        assertNull(binding.readVerified { listOf(replacement) })
        assertThrows(TaskHold::class.java) {
            reopened.bindCalendarProof(op, CalendarEventProof.of(candidate.eventId, candidate.details).withExpectedRow(42))
        }
        val v1 = binding.encode().split(':').take(3).joinToString(":").replaceFirst("v2:", "v1:")
        assertNull(CalendarEventProof.decode(v1))
        assertNull(reopened.reconcileCalendarCreate(op) { it.readVerified { listOf(replacement) } })
        assertTrue(op in reopened.pending && reopened.calendarViewProofs().isEmpty())
        assertEquals(CalendarViewState.UNAVAILABLE,
            viewOwnedCalendarEvent(binding, true, { it.readVerified { listOf(replacement) } }) { error("replacement row") }.state)
        assertEquals(0, writes)
    }

    @Test fun knownIncorrectInsertReceiptPinsObservedRowBeforeAnyReadback() = runBlocking {
        val exact = plan()
        var run = base
        var writes = 0
        lateinit var replacement: CalendarRow
        assertThrows(TaskHold::class.java) {
            ApprovedCalendarCreate(exact) { run = run.bindCalendarProof(op, it) }.execute(
                { emptyList() },
                { id, details ->
                    writes++
                    replacement = CalendarRow(42, id, details, confirmed = true, deleted = false, timed = true, recurring = false,
                        endZoneId = details.zone.id)
                    41L // Provider returned one row identity, then exposed a different one.
                },
                { listOf(replacement) })
        }
        val reopened = StudioRun.read(run.json())
        assertNull(reopened.reconcileCalendarCreate(op) { it.readVerified { listOf(replacement) } })
        assertTrue(op in reopened.pending && reopened.calendarViewProofs().isEmpty())
        assertEquals(1, writes)
    }

    @Test fun statusOnlyCancellationCannotReconcileOrOpenAndNeverWritesAgain() = runBlocking {
        val provider = Provider()
        lateinit var proof: CalendarEventProof
        val event = provider.create(ApprovedCalendarCreate(plan()) { proof = it }).row
        provider.rows[event.rowId] = event.copy(confirmed = false, deleted = false)
        val pending = base.withFacts(calendarProofKey(op) to proof.encode())
        assertNull(pending.reconcileCalendarCreate(op) { provider.read(it) })
        assertTrue(op in pending.pending)
        assertEquals(CalendarViewState.UNAVAILABLE,
            viewOwnedCalendarEvent(proof, true, provider::read) { error("canceled row must never be opened") }.state)
        assertThrows(TaskHold::class.java) { provider.create(ApprovedCalendarCreate(plan()) {}) }
        assertEquals(1, provider.writes)
    }

    @Test fun reuseRequiresUniqueIdentityEvenIfOtherRowHasDifferentTitleAndStatus() = runBlocking {
        for (confirmed in listOf(true, false)) for (deleted in listOf(false, true)) {
            val provider = Provider()
            lateinit var proof: CalendarEventProof
            val original = provider.create(ApprovedCalendarCreate(plan()) { proof = it }).row
            val other = original.copy(rowId = 3000, details = original.details.copy(title = "Different title"),
                confirmed = confirmed, deleted = deleted)
            provider.rows[other.rowId] = other
            var pending = base
            assertThrows(TaskHold::class.java) {
                provider.create(ApprovedCalendarCreate(plan()) { pending = pending.withFacts(calendarProofKey(op) to it.encode()) })
            }
            assertEquals(proof, CalendarEventProof.decode(pending.fact(calendarProofKey(op))))
            assertNull(pending.reconcileCalendarCreate(op) { provider.read(it) })
            assertTrue(op in pending.pending)
            assertEquals(CalendarViewState.UNAVAILABLE,
                viewOwnedCalendarEvent(proof, true, provider::read) { error("ambiguous identity") }.state)
            assertEquals(1, provider.writes)
            provider.rows.remove(other.rowId)
            assertTrue(provider.create(ApprovedCalendarCreate(plan()) {}).reused)
            assertEquals(1, provider.writes)
        }
    }

    @Test fun matchingEventBindsActualOpaqueIdAndRejectedJournalCausesZeroWrites() {
        val provider = Provider()
        val plan = plan()
        assertThrows(IllegalStateException::class.java) {
            provider.create(ApprovedCalendarCreate(plan) { error("journal unavailable") })
        }
        assertEquals(0, provider.writes)
        var binding = ""
        val first = provider.create(ApprovedCalendarCreate(plan) { binding = it.encode() })
        val reused = provider.create(ApprovedCalendarCreate(plan) { assertEquals(binding, it.encode()) })
        assertFalse(first.reused)
        assertTrue(reused.reused)
        assertEquals(first.row, reused.row)
        assertEquals(1, provider.writes)
        val approvals = CalendarCreateApprovals()
        approvals.allow(args, plan) {}
        assertThrows(ToolApprovalDenied::class.java) {
            approvals.take(Json.parseToJsonElement("""{"title":"changed"}""").jsonObject)
        }
        assertThrows(ToolApprovalDenied::class.java) { approvals.take(args) }
    }
}
