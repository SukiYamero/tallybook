package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ListingAnalysisTest {

  private val own = DatasetId.parse("ds-own")!!
  private val other = DatasetId.parse("ds-xyz")!!
  private val lower = DatasetId.parse("ds-aaa")!!

  private fun recognized(
      id: String,
      kind: SyncFileKind,
      dataset: DatasetId = own,
      formatVersion: Int = SYNC_FILE_FORMAT_VERSION,
      supersedes: List<String> = emptyList(),
      size: Long? = 100,
  ) =
      SyncFile.Recognized(
          fileId = id,
          kind = kind,
          datasetId = dataset,
          node = "node",
          formatVersion = formatVersion,
          sha256 = "sha",
          contentHash = "hash".takeIf { kind == SyncFileKind.Base },
          manifestSha256 = "manifest".takeIf { kind == SyncFileKind.Base },
          supersedes = supersedes,
          size = size,
          md5Checksum = null,
          sha256Checksum = null,
      )

  private fun base(id: String, vararg supersedes: String, dataset: DatasetId = own) =
      recognized(id, SyncFileKind.Base, dataset, supersedes = supersedes.toList())

  private fun change(id: String, size: Long? = 100, dataset: DatasetId = own) =
      recognized(id, SyncFileKind.Change, dataset, size = size)

  private fun input(
      files: List<SyncFile> = emptyList(),
      applied: Set<String> = emptySet(),
      quarantined: Set<String> = emptySet(),
      reasons: Map<String, QuarantineReason> = emptyMap(),
      knownManifests: Map<String, Set<String>> = emptyMap(),
      lastKnownBases: Set<String> = emptySet(),
      stagedFileId: String? = null,
      heldWinner: DatasetId? = null,
  ) =
      ListingInput(
          files = files,
          datasetId = own,
          applied = applied,
          quarantined = quarantined.associateWith { QuarantineReason.DecodeFailed } + reasons,
          knownManifests = knownManifests,
          lastKnownBases = lastKnownBases,
          stagedFileId = stagedFileId,
          maxFormatVersion = SYNC_FILE_FORMAT_VERSION,
          heldWinner = heldWinner,
      )

  private fun ready(input: ListingInput) = assertIs<ListingDecision.Ready>(analyze(input))

  private fun choice(input: ListingInput) =
      assertIs<ListingDecision.ChoiceRequired>(analyze(input)).reason

  private fun plan(
      ready: ListingDecision.Ready,
      outboxEmpty: Boolean = true,
      onStop: Boolean = false,
  ) = planCompaction(ready, outboxEmpty, onStop)

  private fun ids(files: List<SyncFile.Recognized>) = files.map { it.fileId }

  @Test
  fun anUnrecognizedFileRequiresAnUpdateWhateverItsDataset() {
    val files = listOf(SyncFile.Unrecognized("u1", "future", null), base("b1", dataset = other))

    assertEquals(ListingDecision.UpdateRequired(listOf("u1")), analyze(input(files)))
  }

  @Test
  fun anAccessCheckFileNeverRequiresAnUpdate() {
    val own = listOf(base("b1"), change("c1"))
    val withCheck = own + SyncFile.Unrecognized("check", ACCESS_CHECK_KIND, null)
    val applied = setOf("b1", "c1")

    assertEquals(
        analyze(input(own, applied = applied)),
        analyze(input(withCheck, applied = applied)),
    )
    assertIs<ListingDecision.Ready>(analyze(input(withCheck, applied = applied)))
  }

  @Test
  fun anAccessCheckFileNeverEntersACompactionPlan() {
    val files =
        listOf(base("b1"), change("c1"), SyncFile.Unrecognized("check", ACCESS_CHECK_KIND, null))
    val ready = ready(input(files, applied = setOf("b1", "c1")))

    val plan = checkNotNull(plan(ready))

    assertEquals(listOf("b1", "c1"), plan.manifest)
    assertEquals(listOf("c1"), plan.cleanup)
    assertFalse("check" in plan.manifest + plan.download + plan.supersedes + plan.cleanup)
  }

  @Test
  fun anUnknownKindStillRequiresAnUpdateNextToAnAccessCheckFile() {
    val files =
        listOf(
            SyncFile.Unrecognized("check", ACCESS_CHECK_KIND, null),
            SyncFile.Unrecognized("u1", "future-kind", null),
        )

    assertEquals(ListingDecision.UpdateRequired(listOf("u1")), analyze(input(files)))
  }

  @Test
  fun aNewerFormatOfAKnownKindStillRequiresAnUpdateNextToAnAccessCheckFile() {
    val files =
        listOf(
            SyncFile.Unrecognized("check", ACCESS_CHECK_KIND, null),
            SyncFile.Unrecognized("n1", SyncFileKind.Base.wireName, 2),
        )

    assertEquals(ListingDecision.UpdateRequired(listOf("n1")), analyze(input(files)))
  }

  @Test
  fun aNewerFormatOfAnyDatasetRequiresAnUpdate() {
    val newer = recognized("n1", SyncFileKind.Change, other, formatVersion = 2)
    val ownNewer = recognized("n2", SyncFileKind.Base, formatVersion = 3)

    assertEquals(
        ListingDecision.UpdateRequired(listOf("n1", "n2")),
        analyze(input(listOf(newer, base("b"), ownNewer))),
    )
  }

  @Test
  fun anUpdateOutranksEveryOtherRule() {
    val files =
        listOf(
            SyncFile.Unrecognized("u1", "future", 2),
            base("b-lower", dataset = lower),
            SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base),
        )

    assertIs<ListingDecision.UpdateRequired>(
        analyze(input(files, lastKnownBases = setOf("gone"), quarantined = setOf("bad")))
    )
  }

  @Test
  fun anUnreadableBaseRequiresAChoice() {
    val files =
        listOf(base("b1"), SyncFile.Unreadable("bad", "missing:contentHash", SyncFileKind.Base))

    assertEquals(ChoiceReason.UnreadableBase, choice(input(files, applied = setOf("b1"))))
  }

  @Test
  fun anUnreadableFileOfUnknownKindPausesLikeABase() {
    val files = listOf(SyncFile.Unreadable("bad", "missing:tallybookKind"))

    assertEquals(ChoiceReason.UnreadableBase, choice(input(files)))
  }

  @Test
  fun aQuarantinedBaseOfThisDatasetRequiresAChoice() {
    val files = listOf(base("b1"), base("b2"))

    assertEquals(
        ChoiceReason.UnreadableBase,
        choice(input(files, applied = setOf("b1"), quarantined = setOf("b2"))),
    )
  }

  @Test
  fun aChoiceOutranksMissingBases() {
    val files = listOf(SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base))

    assertEquals(ChoiceReason.UnreadableBase, choice(input(files, lastKnownBases = setOf("gone"))))
  }

  @Test
  fun anEmptyListingWithKnownBasesAsksForConfirmationInsteadOfAFirstBase() {
    assertEquals(
        ListingDecision.ConfirmBasesMissing(setOf("b1", "b2")),
        analyze(input(lastKnownBases = setOf("b1", "b2"))),
    )
  }

  @Test
  fun changesWithoutAnyBaseStillAskForConfirmationWhenBasesWereKnown() {
    val decision =
        analyze(input(listOf(change("c1")), applied = setOf("c1"), lastKnownBases = setOf("b1")))

    assertEquals(ListingDecision.ConfirmBasesMissing(setOf("b1")), decision)
  }

  @Test
  fun aListedBaseIsNotMissingEvenWhenItIsNotTheKnownOne() {
    val files = listOf(base("b2"))

    assertIs<ListingDecision.Ready>(
        analyze(input(files, applied = setOf("b2"), lastKnownBases = setOf("b1")))
    )
  }

  @Test
  fun aStagedBaseCountsAsListedDuringReconcile() {
    val decision = analyze(input(lastKnownBases = setOf("b1"), stagedFileId = "staged"))

    assertIs<ListingDecision.Ready>(decision)
  }

  @Test
  fun aStagedBaseCountsAsListedForTheFirstBaseToo() {
    assertIs<ListingDecision.Ready>(analyze(input(stagedFileId = "staged")))
  }

  @Test
  fun aListedStagedBaseDoesNotPauseAsUnmergeable() {
    val decision = ready(input(listOf(base("staged")), stagedFileId = "staged"))

    assertEquals(listOf("staged"), decision.currentBases)
    assertTrue(decision.toApply.isEmpty())
  }

  @Test
  fun aMissingBaseOutranksAnUnappliedFile() {
    val decision = analyze(input(listOf(change("c1")), lastKnownBases = setOf("b1")))

    assertIs<ListingDecision.ConfirmBasesMissing>(decision)
  }

  @Test
  fun anUnappliedFileOfThisDatasetIsToApplyNotAStop() {
    val files = listOf(base("b1"), change("c1"))

    assertEquals(listOf("c1"), ids(ready(input(files, applied = setOf("b1"))).toApply))
  }

  @Test
  fun aQuarantinedUnappliedFileDoesNotBlockMerging() {
    val files = listOf(base("b1"), change("c1"))

    val decision = ready(input(files, applied = setOf("b1"), quarantined = setOf("c1")))

    assertEquals(listOf("c1"), decision.unreadableChanges)
  }

  @Test
  fun aQuarantinedFileThisDatabaseAlreadyAppliedIsNotUnreadable() {
    val files = listOf(base("b1"), change("c1"))

    val decision = ready(input(files, applied = setOf("b1", "c1"), quarantined = setOf("c1")))

    assertEquals(emptyList(), decision.unreadableChanges)
    assertEquals(emptyList(), ids(decision.uncoveredChanges))
  }

  @Test
  fun aQuarantinedFileAnAppliedBaseCoversIsNotUnreadableAndDoesNotBlockCompaction() {
    val files = listOf(base("b1"), change("c1"), change("c2"))
    val known = mapOf("b1" to setOf("c1"))

    val decision =
        ready(
            input(
                files,
                applied = setOf("b1", "c2"),
                quarantined = setOf("c1"),
                knownManifests = known,
            )
        )

    assertEquals(emptyList(), decision.unreadableChanges)
    assertEquals(listOf("b1", "c2"), decision.datasetFiles)
    assertEquals(listOf("b1", "c2"), plans(decision).manifest)
  }

  @Test
  fun aQuarantinedFileCoveredOnlyByASupersededAppliedBaseIsNotUnreadableEither() {
    val files = listOf(base("b1"), base("b2", "b1"), change("c1"))
    val known = mapOf("b1" to setOf("c1"), "b2" to setOf("b1"))

    val decision =
        ready(
            input(
                files,
                applied = setOf("b1", "b2"),
                quarantined = setOf("c1"),
                knownManifests = known,
            )
        )

    assertEquals(emptyList(), decision.unreadableChanges)
  }

  @Test
  fun anAppliedFileDoesNotBlockMerging() {
    val files = listOf(base("b1"), change("c1"))

    assertIs<ListingDecision.Ready>(analyze(input(files, applied = setOf("b1", "c1"))))
  }

  @Test
  fun aDatasetWithoutBasesNeedsAFirstBaseNamingOnlyAppliedFiles() {
    val files = listOf(change("c1"), change("c2"))

    assertEquals(
        ListingDecision.NeedsFirstBase(listOf("c1", "c2"), emptyList()),
        analyze(input(files, applied = setOf("c1", "c2"))),
    )
  }

  @Test
  fun anEmptyListingWithNothingKnownNeedsAnEmptyFirstBase() {
    assertEquals(ListingDecision.NeedsFirstBase(emptyList(), emptyList()), analyze(input()))
  }

  @Test
  fun aFirstBaseNeverNamesAFileThisDatabaseDidNotApply() {
    val files = listOf(change("mine"), change("quarantined"))

    val decision =
        analyze(input(files, applied = setOf("mine", "gone"), quarantined = setOf("quarantined")))

    assertEquals(ListingDecision.NeedsFirstBase(listOf("mine"), emptyList()), decision)
  }

  @Test
  fun aSingleBaseWithItsCoveredChangesLeavesOnlyNewChangesUncovered() {
    val files = listOf(base("b1"), change("c1"), change("c2"))
    val known = mapOf("b1" to setOf("c1"))

    val decision = ready(input(files, applied = setOf("b1", "c1", "c2"), knownManifests = known))

    assertEquals(listOf("b1"), decision.currentBases)
    assertEquals(emptyList(), decision.protectionBases)
    assertEquals(listOf("c2"), ids(decision.uncoveredChanges))
    assertEquals(emptyList(), decision.toApply)
    assertEquals(emptyList(), decision.unreadableChanges)
    assertEquals(listOf("b1", "c1", "c2"), decision.datasetFiles)
  }

  @Test
  fun aChangeCoveredOnlyByAProtectionBaseIsUncovered() {
    val files = listOf(base("b1"), base("b2", "b1"), change("c1"))
    val known = mapOf("b1" to setOf("c1"), "b2" to emptySet())

    val decision = ready(input(files, applied = setOf("b1", "b2", "c1"), knownManifests = known))

    assertEquals(listOf("c1"), ids(decision.uncoveredChanges))
  }

  @Test
  fun aSupersededBaseIsProtectionAndTheSupersedingOneIsCurrent() {
    val files = listOf(base("b1"), base("b2", "b1"))

    val decision = ready(input(files, applied = setOf("b1", "b2")))

    assertEquals(listOf("b2"), decision.currentBases)
    assertEquals(listOf("b1"), decision.protectionBases)
  }

  @Test
  fun aBaseSupersededOnlyByAProtectionBaseIsNotProtection() {
    val files = listOf(base("b1"), base("b2", "b1"), base("b3", "b2"))

    val decision = ready(input(files, applied = setOf("b1", "b2", "b3")))

    assertEquals(listOf("b3"), decision.currentBases)
    assertEquals(listOf("b2"), decision.protectionBases)
  }

  @Test
  fun twoBasesNoneSupersedesAreBothCurrent() {
    val files = listOf(base("b1"), base("b2"))

    val decision = ready(input(files, applied = setOf("b1", "b2")))

    assertEquals(listOf("b1", "b2"), decision.currentBases)
  }

  @Test
  fun anUnreadableChangeIsSkippedAndKept() {
    val files =
        listOf(
            base("b1"),
            change("c1"),
            change("c2"),
            SyncFile.Unreadable("bad", "invalid:datasetId", SyncFileKind.Change),
        )

    val decision = ready(input(files, applied = setOf("b1", "c1"), quarantined = setOf("c2")))

    assertEquals(listOf("bad", "c2"), decision.unreadableChanges.sorted())
    assertEquals(listOf("c1"), ids(decision.uncoveredChanges))
  }

  @Test
  fun anUnreadableChangeBlocksCompaction() {
    val files =
        listOf(base("b1"), SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Change))

    assertNull(plan(ready(input(files, applied = setOf("b1")))))
  }

  @Test
  fun aQuarantinedChangeBlocksCompactionAndIsNeverInTheManifest() {
    val files = listOf(base("b1"), change("c1"), change("c2"))

    val decision = ready(input(files, applied = setOf("b1", "c1"), quarantined = setOf("c2")))

    assertFalse("c2" in decision.datasetFiles)
    assertNull(plan(decision))
  }

  private fun readyWithChanges(count: Int, size: Long? = 100) =
      ready(
          input(
              listOf(base("b1")) + List(count) { change("c$it", size) },
              applied = setOf("b1") + List(count) { "c$it" },
          )
      )

  @Test
  fun compactionIsDueAtFiftyUncoveredChanges() {
    assertFalse(compactionDue(readyWithChanges(49), baseBytes = 1_000_000_000))
    assertTrue(compactionDue(readyWithChanges(50), baseBytes = 1_000_000_000))
  }

  @Test
  fun compactionIsDueAtHalfTheBaseBytesWithAFloorOf256KiB() {
    val floor = 256L * 1024
    assertFalse(compactionDue(readyWithChanges(2, size = floor / 2 - 1), baseBytes = 0))
    assertTrue(compactionDue(readyWithChanges(2, size = floor / 2), baseBytes = 0))

    val bigBase = 10L * 1024 * 1024
    assertFalse(compactionDue(readyWithChanges(2, size = bigBase / 4 - 1), baseBytes = bigBase))
    assertTrue(compactionDue(readyWithChanges(2, size = bigBase / 4), baseBytes = bigBase))
  }

  @Test
  fun aLoweredChangeCountMakesACompactionDueSooner() {
    val three = CompactionThresholds(changeCount = 3)

    assertFalse(compactionDue(readyWithChanges(2), baseBytes = 1_000_000_000, thresholds = three))
    assertTrue(compactionDue(readyWithChanges(3), baseBytes = 1_000_000_000, thresholds = three))
    assertFalse(compactionDue(readyWithChanges(3), baseBytes = 1_000_000_000))
  }

  @Test
  fun theDefaultThresholdsAreTheDocumentedOnes() {
    assertEquals(50, CompactionThresholds.Default.changeCount)
    assertEquals(256L * 1024, CompactionThresholds.Default.minBytes)
  }

  @Test
  fun changesOfUnknownSizeCountOnlyByNumber() {
    assertFalse(compactionDue(readyWithChanges(10, size = null), baseBytes = 0))
    assertTrue(compactionDue(readyWithChanges(50, size = null), baseBytes = 0))
  }

  @Test
  fun noUncoveredChangesIsNeverDue() {
    assertFalse(compactionDue(readyWithChanges(0), baseBytes = 0))
  }

  @Test
  fun aSingleDevicesNormalLifeFromFirstBaseToTheNextCleanup() {
    assertEquals(ListingDecision.NeedsFirstBase(emptyList(), emptyList()), analyze(input()))

    var files = listOf(base("b1"), change("c1"), change("c2"))
    var applied = setOf("b1", "c1", "c2")
    var known = mapOf("b1" to emptySet<String>())
    var decision = ready(input(files, applied, knownManifests = known))
    assertEquals(listOf("c1", "c2"), ids(decision.uncoveredChanges))

    var plan = assertIs<CompactionPlan>(plan(decision))
    assertEquals(listOf("b1", "c1", "c2"), plan.manifest)
    assertEquals(listOf("b1", "c1", "c2"), plan.download)
    assertEquals(listOf("b1"), plan.supersedes)
    assertEquals(listOf("c1", "c2"), plan.cleanup)

    files = listOf(base("b1"), base("b2", "b1"), change("c3"))
    applied = setOf("b1", "b2", "c1", "c2", "c3")
    known = mapOf("b1" to emptySet(), "b2" to setOf("b1", "c1", "c2"))
    decision = ready(input(files, applied, knownManifests = known))
    assertEquals(listOf("b2"), decision.currentBases)
    assertEquals(listOf("b1"), decision.protectionBases)
    assertEquals(listOf("c3"), ids(decision.uncoveredChanges))

    plan = assertIs<CompactionPlan>(plan(decision))
    assertEquals(listOf("b1", "b2", "c3"), plan.manifest)
    assertEquals(listOf("b2", "c3"), plan.download)
    assertEquals(listOf("b2"), plan.supersedes)
    assertEquals(listOf("b1", "c3"), plan.cleanup)
  }

  @Test
  fun theProtectionBaseIsNeverDownloadedButIsCleanedUpByTheNextPlan() {
    val files = listOf(base("b1"), base("b2", "b1"))

    val plan = assertIs<CompactionPlan>(plan(ready(input(files, applied = setOf("b1", "b2")))))

    assertFalse("b1" in plan.download)
    assertTrue("b1" in plan.cleanup)
    assertFalse("b2" in plan.cleanup)
  }

  @Test
  fun coveredChangesStillListedAreCleanedUpButNotDownloaded() {
    val files = listOf(base("b1"), change("c1"), change("c2"))
    val known = mapOf("b1" to setOf("c1"))
    val decision = ready(input(files, applied = setOf("b1", "c1", "c2"), knownManifests = known))

    val plan = assertIs<CompactionPlan>(plan(decision))

    assertEquals(listOf("b1", "c2"), plan.download)
    assertEquals(listOf("c1", "c2"), plan.cleanup)
  }

  @Test
  fun twoCurrentBasesAreFoldedByThePlan() {
    val files = listOf(base("b1"), base("b2"), change("c1"))
    val known = mapOf("b1" to emptySet<String>(), "b2" to emptySet())

    val plan =
        assertIs<CompactionPlan>(
            plan(ready(input(files, applied = setOf("b1", "b2", "c1"), knownManifests = known)))
        )

    assertEquals(listOf("b1", "b2"), plan.supersedes)
    assertEquals(listOf("b1", "b2", "c1"), plan.download)
    assertEquals(listOf("c1"), plan.cleanup)
  }

  @Test
  fun aChangeListedAfterThePlanIsNotInIt() {
    val before = listOf(base("b1"), change("c1"))
    val plan =
        assertIs<CompactionPlan>(plan(ready(input(before, applied = setOf("b1", "c1", "late")))))

    val after = ready(input(before + change("late"), applied = setOf("b1", "c1", "late")))

    assertFalse("late" in plan.manifest)
    assertFalse("late" in plan.cleanup)
    assertTrue("late" in after.datasetFiles)
    assertTrue("late" in ids(after.uncoveredChanges))
  }

  @Test
  fun noPlanWithoutAnyBase() {
    assertNull(plan(ready(input(stagedFileId = "staged"))))
  }

  @Test
  fun noPlanWhenNotCaughtUpOrOutboxNotEmptyOrOnStop() {
    val decision = ready(input(listOf(base("b1")), applied = setOf("b1")))
    val notCaughtUp = decision.copy(toApply = listOf(change("c1")))

    assertNull(plan(notCaughtUp))
    assertNull(plan(decision, outboxEmpty = false))
    assertNull(plan(decision, onStop = true))
    assertIs<CompactionPlan>(plan(decision))
  }

  @Test
  fun anAnalysisOfTheSameInputIsDeterministic() {
    val subject = input(listOf(base("b1"), change("c1")), applied = setOf("b1", "c1"))

    assertEquals(analyze(subject), analyze(subject))
  }

  private fun future(vararg ids: String) = ids.associateWith { QuarantineReason.FutureStamp }

  private fun declined(vararg ids: String) = ids.associateWith { QuarantineReason.Declined }

  private fun plans(ready: ListingDecision.Ready) = assertIs<CompactionPlan>(plan(ready))

  @Test
  fun datasetIdsOrderByCodeUnits() {
    val ids = listOf("b", "a1", "a", "a-", "0", "z").map { DatasetId.parse(it)!! }

    assertEquals(listOf("0", "a", "a-", "a1", "b", "z"), ids.sorted().map { it.value })
  }

  @Test
  fun anUpdateOutranksAConvergence() {
    val files = listOf(SyncFile.Unrecognized("u1", "future", 2), base("x", dataset = lower))

    assertIs<ListingDecision.UpdateRequired>(analyze(input(files)))
  }

  @Test
  fun aConvergenceOutranksAChoiceMissingBasesAndTheFirstBase() {
    val unreadable = SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base)
    val files = listOf(base("x", dataset = lower), unreadable)

    assertEquals(
        ListingDecision.ConvergeTo(lower),
        analyze(input(files, lastKnownBases = setOf("gone"))),
    )
    assertEquals(
        ListingDecision.ConvergeTo(lower),
        analyze(input(listOf(change("x", dataset = lower)))),
    )
  }

  @Test
  fun aHeldConvergenceLetsTheDatasetGoOnWithItsOwnFiles() {
    val files = listOf(base("b1"), change("c1"), base("low-base", dataset = lower))
    val held = input(files, applied = setOf("b1"), heldWinner = lower)

    val decision = ready(held)

    assertEquals(listOf("c1"), ids(decision.toApply))
    assertEquals(emptyList(), decision.absorbed)
    assertEquals(listOf("b1", "c1"), decision.datasetFiles)
    assertEquals(lower, held.heldConvergence())
    assertEquals(ListingDecision.ConvergeTo(lower), analyze(input(files, applied = setOf("b1"))))
    assertNull(input(files, applied = setOf("b1")).heldConvergence())
  }

  @Test
  fun theFilesOfAHeldDatasetNeverEnterACompactionPlan() {
    val files =
        listOf(
            base("b1"),
            change("c1"),
            base("low-base", dataset = lower),
            change("low-change", dataset = lower),
        )
    val decision = ready(input(files, applied = setOf("b1", "c1"), heldWinner = lower))

    val plan = checkNotNull(plan(decision))

    assertEquals(listOf("b1", "c1"), plan.manifest)
    assertEquals(listOf("b1", "c1"), plan.download)
    assertEquals(listOf("c1"), plan.cleanup)
    assertTrue(plan.manifest.none { it.startsWith("low") })
  }

  @Test
  fun aDatasetWithoutABaseStillNamesOnlyItsOwnAppliedFilesWhileHeld() {
    val files = listOf(change("c1"), change("low-change", dataset = lower))

    val decision =
        assertIs<ListingDecision.NeedsFirstBase>(
            analyze(input(files, applied = setOf("c1", "low-change"), heldWinner = lower))
        )

    assertEquals(listOf("c1"), decision.manifest)
  }

  @Test
  fun aHeldWinnerBlocksNoLowerDatasetThanItself() {
    val lowest = DatasetId.parse("ds-000")!!
    val files =
        listOf(base("b1"), change("low", dataset = lower), change("lowest", dataset = lowest))

    assertEquals(
        ListingDecision.ConvergeTo(lowest),
        analyze(input(files, applied = setOf("b1"), heldWinner = lower)),
    )
    assertNull(input(files, applied = setOf("b1"), heldWinner = lower).heldConvergence())
  }

  @Test
  fun aHeldWinnerThatIsNoLongerListedHoldsNothing() {
    val files = listOf(base("b1"), change("c1"))
    val held = input(files, applied = setOf("b1", "c1"), heldWinner = lower)

    assertIs<ListingDecision.Ready>(analyze(held))
    assertNull(held.heldConvergence())
  }

  @Test
  fun aChoiceOutranksMissingBasesAndTheFirstBase() {
    val files = listOf(SyncFile.Unreadable("bad", "missing:sha256"))

    assertEquals(ChoiceReason.UnreadableBase, choice(input(files, lastKnownBases = setOf("gone"))))
    assertEquals(ChoiceReason.UnreadableBase, choice(input(files)))
  }

  @Test
  fun convergenceTargetsTheLowestOfThreeDatasets() {
    val lowest = DatasetId.parse("ds-000")!!
    val files =
        listOf(
            change("c-low", dataset = lower),
            change("c-lowest", dataset = lowest),
            change("c-high", dataset = other),
            base("b1"),
        )

    assertEquals(ListingDecision.ConvergeTo(lowest), analyze(input(files, applied = setOf("b1"))))
  }

  @Test
  fun aHigherDatasetIsIgnoredEntirely() {
    val files =
        listOf(base("b1"), change("c1"), base("x", dataset = other), change("y", dataset = other))

    val decision = ready(input(files, applied = setOf("b1", "c1")))

    assertEquals(emptyList(), decision.toApply)
    assertEquals(emptyList(), decision.absorbed)
    assertEquals(listOf("b1", "c1"), decision.datasetFiles)
    assertEquals(listOf("c1"), ids(decision.uncoveredChanges))
  }

  @Test
  fun anAppliedFileOfALowerDatasetIsAbsorbedNotAConvergence() {
    val files = listOf(base("b1"), change("old-2", dataset = lower), base("old-1", dataset = lower))
    val known = mapOf("b1" to emptySet<String>())

    val decision =
        ready(input(files, applied = setOf("b1", "old-1", "old-2"), knownManifests = known))

    assertEquals(listOf("old-1", "old-2"), ids(decision.absorbed))
    assertEquals(listOf("b1"), decision.datasetFiles)
    assertEquals(emptyList(), decision.toApply)
  }

  @Test
  fun aLowerFileNotYetAppliedWinsOverAnAbsorbedOne() {
    val files = listOf(change("old", dataset = lower), change("new", dataset = lower), base("b1"))

    assertEquals(
        ListingDecision.ConvergeTo(lower),
        analyze(input(files, applied = setOf("b1", "old"))),
    )
  }

  @Test
  fun aQuarantinedFileOfAnotherDatasetIsNotAbsorbed() {
    val files = listOf(base("b1"), change("old", dataset = lower))
    val reasons = mapOf("old" to QuarantineReason.DecodeFailed)

    val decision = ready(input(files, applied = setOf("b1", "old"), reasons = reasons))

    assertEquals(emptyList(), decision.absorbed)
  }

  @Test
  fun absorbedFilesFeedThePlanManifestDownloadAndCleanup() {
    val files =
        listOf(
            base("b1"),
            change("c1"),
            base("old-b", dataset = lower),
            change("old-c", dataset = lower),
        )
    val applied = setOf("b1", "c1", "old-b", "old-c")

    val plan = plans(ready(input(files, applied, knownManifests = mapOf("b1" to emptySet()))))

    assertEquals(listOf("b1", "c1", "old-b", "old-c"), plan.manifest)
    assertEquals(listOf("b1", "c1", "old-b", "old-c"), plan.download)
    assertEquals(listOf("b1"), plan.supersedes)
    assertEquals(listOf("c1", "old-b", "old-c"), plan.cleanup)
  }

  @Test
  fun absorbedFilesMakeACompactionDueWhateverTheChanges() {
    val files = listOf(base("b1"), change("old", dataset = lower))
    val known = mapOf("b1" to emptySet<String>())
    val decision = ready(input(files, setOf("b1", "old"), knownManifests = known))

    assertTrue(compactionDue(decision, baseBytes = 1_000_000_000))
    assertFalse(compactionDue(readyWithChanges(0), baseBytes = 1_000_000_000))
  }

  @Test
  fun aForeignChangeAndAForeignCurrentBaseAreToApplyButAProtectionBaseIsNot() {
    val files =
        listOf(
            change("c-foreign-2"),
            base("b-protection"),
            base("b-foreign", "b-protection"),
            change("c-foreign-1"),
            base("b-mine"),
        )

    val decision = ready(input(files, applied = setOf("b-mine")))

    assertEquals(listOf("b-foreign", "b-mine"), decision.currentBases)
    assertEquals(listOf("b-protection"), decision.protectionBases)
    assertEquals(listOf("b-foreign", "c-foreign-1", "c-foreign-2"), ids(decision.toApply))
  }

  @Test
  fun theStagedFileIsNeverToApply() {
    val files = listOf(base("b1"), change("staged"))

    val decision = ready(input(files, applied = setOf("b1"), stagedFileId = "staged"))

    assertEquals(emptyList(), decision.toApply)
  }

  @Test
  fun aForeignChangeCoveredByAKnownManifestIsNotUncovered() {
    val files = listOf(base("b-foreign"), change("c-foreign"), change("c-new"))
    val known = mapOf("b-foreign" to setOf("c-foreign"))

    val decision =
        ready(input(files, applied = setOf("b-foreign", "c-foreign"), knownManifests = known))

    assertEquals(listOf("c-new"), ids(decision.uncoveredChanges))
    assertEquals(listOf("c-new"), ids(decision.toApply))
  }

  @Test
  fun aFirstBaseAfterForeignChangesNamesOnlyAppliedFilesAndStillListsWhatToApply() {
    val files = listOf(change("applied"), change("unapplied"), change("quarantined"))

    val decision =
        assertIs<ListingDecision.NeedsFirstBase>(
            analyze(input(files, applied = setOf("applied"), quarantined = setOf("quarantined")))
        )

    assertEquals(listOf("applied"), decision.manifest)
    assertEquals(listOf("unapplied"), ids(decision.toApply))
  }

  @Test
  fun aFirstBaseNeverNamesAFileOfAnotherDataset() {
    val files = listOf(change("mine"), change("old", dataset = lower))

    val decision = analyze(input(files, applied = setOf("mine", "old")))

    assertEquals(ListingDecision.NeedsFirstBase(listOf("mine"), emptyList()), decision)
  }

  @Test
  fun aDeclinedBaseThatSupersedesAGoodOneLeavesTheGoodOneCurrent() {
    val files = listOf(base("b1"), base("u", "b1"), change("c1"))

    val decision = ready(input(files, reasons = declined("u")))

    assertEquals(listOf("b1"), decision.currentBases)
    assertEquals(emptyList(), decision.protectionBases)
    assertEquals(listOf("b1", "c1"), ids(decision.toApply))
    assertEquals(listOf("b1", "c1"), decision.datasetFiles)
    assertEquals(emptyList(), decision.unreadableChanges)
    assertEquals(emptyList(), decision.absorbed)
    assertEquals(listOf("c1"), ids(decision.uncoveredChanges))
  }

  @Test
  fun aDeclinedBaseIsNeverInAPlan() {
    val files = listOf(base("b1"), base("u", "b1"), change("c1"))

    val plan = plans(ready(input(files, applied = setOf("b1", "c1"), reasons = declined("u"))))

    assertEquals(listOf("b1", "c1"), plan.manifest)
    assertEquals(listOf("b1", "c1"), plan.download)
    assertEquals(listOf("b1"), plan.supersedes)
    assertEquals(listOf("c1"), plan.cleanup)
    assertFalse("u" in plan.manifest + plan.download + plan.supersedes + plan.cleanup)
  }

  @Test
  fun aBaseTheSupersederManifestDoesNotNameIsAppliedNotProtection() {
    val files = listOf(base("b1"), base("b2", "b1"))
    val known = mapOf("b2" to setOf("c0"))

    val decision = ready(input(files, applied = setOf("b2"), knownManifests = known))

    assertEquals(listOf("b2"), decision.currentBases)
    assertEquals(emptyList(), decision.protectionBases)
    assertEquals(listOf("b1"), ids(decision.toApply))
    assertNull(plan(decision))
  }

  @Test
  fun aBaseTheSupersederManifestNamesIsProtectionAndNeverApplied() {
    val files = listOf(base("b1"), base("b2", "b1"))
    val known = mapOf("b2" to setOf("b1"))

    val decision = ready(input(files, applied = setOf("b1", "b2"), knownManifests = known))

    assertEquals(listOf("b1"), decision.protectionBases)
    assertEquals(emptyList(), decision.toApply)
  }

  @Test
  fun aSupersededBaseWaitsForItsSupersedersManifestBeforeItIsJudged() {
    val files = listOf(base("b1"), base("b2", "b1"))

    val decision = ready(input(files))

    assertEquals(listOf("b2"), ids(decision.toApply))
    assertEquals(listOf("b1"), decision.protectionBases)
  }

  @Test
  fun anUnnamedBaseOnceAppliedJoinsTheManifestAndTheCleanup() {
    val files = listOf(base("b1"), base("b2", "b1"), change("c1"))
    val known = mapOf("b2" to setOf("c0"))

    val plan =
        assertIs<CompactionPlan>(
            plan(ready(input(files, applied = setOf("b1", "b2", "c1"), knownManifests = known)))
        )

    assertEquals(listOf("b1", "b2", "c1"), plan.manifest)
    assertEquals(listOf("b2", "c1"), plan.download)
    assertEquals(listOf("b1", "c1"), plan.cleanup)
  }

  @Test
  fun aDeclinedUnreadableEntryLeavesTheInput() {
    val files =
        listOf(
            base("b1"),
            SyncFile.Unreadable("bad", "missing:contentHash", SyncFileKind.Base),
            SyncFile.Unreadable("bad-change", "missing:sha256", SyncFileKind.Change),
        )

    val decision =
        ready(input(files, applied = setOf("b1"), reasons = declined("bad", "bad-change")))

    assertEquals(emptyList(), decision.unreadableChanges)
    assertIs<CompactionPlan>(plan(decision))
  }

  @Test
  fun aDeclinedUnreadableBaseNoLongerRaisesAChoice() {
    val files = listOf(SyncFile.Unreadable("bad", "missing:contentHash", SyncFileKind.Base))

    assertIs<ListingDecision.NeedsFirstBase>(analyze(input(files, reasons = declined("bad"))))
    assertEquals(ChoiceReason.UnreadableBase, choice(input(files)))
  }

  @Test
  fun aDeclinedChangeIsNotUnreadableNorInTheManifest() {
    val files = listOf(base("b1"), change("c1"), change("c2"))

    val decision = ready(input(files, applied = setOf("b1", "c1"), reasons = declined("c2")))

    assertEquals(emptyList(), decision.unreadableChanges)
    assertEquals(listOf("b1", "c1"), decision.datasetFiles)
    assertIs<CompactionPlan>(plan(decision))
  }

  @Test
  fun aDeclinedFileOfAnotherDatasetDoesNotConvergeNorAbsorb() {
    val files = listOf(base("b1"), change("old", dataset = lower))

    val unapplied = ready(input(files, applied = setOf("b1"), reasons = declined("old")))
    val applied = ready(input(files, applied = setOf("b1", "old"), reasons = declined("old")))

    assertEquals(emptyList(), unapplied.absorbed)
    assertEquals(emptyList(), applied.absorbed)
  }

  @Test
  fun aDeclinedUnrecognizedFileDoesNotRequireAnUpdate() {
    val files = listOf(base("b1"), SyncFile.Unrecognized("u1", "future", 2))

    assertIs<ListingDecision.Ready>(
        analyze(input(files, applied = setOf("b1"), reasons = declined("u1")))
    )
  }

  @Test
  fun aFutureStampedBaseIsPendingNotAChoice() {
    val files = listOf(base("b1"), base("poison", "b1"), change("c1"))

    val decision = ready(input(files, applied = setOf("c1"), reasons = future("poison")))

    assertEquals(listOf("b1"), decision.currentBases)
    assertEquals(emptyList(), decision.protectionBases)
    assertEquals(listOf("b1"), ids(decision.toApply))
    assertEquals(listOf("poison"), decision.unreadableChanges)
    assertEquals(listOf("b1", "c1"), decision.datasetFiles)
    assertNull(plan(decision))
  }

  @Test
  fun aFutureStampedBaseBlocksACompactionEvenWhenEverythingElseIsApplied() {
    val files = listOf(base("b1"), base("poison", "b1"))

    val decision = ready(input(files, applied = setOf("b1"), reasons = future("poison")))

    assertEquals(listOf("poison"), decision.unreadableChanges)
    assertNull(plan(decision))
  }

  @Test
  fun aFutureStampedBaseStillCountsAsABase() {
    val files = listOf(base("poison"))
    val reasons = future("poison")

    val decision = ready(input(files, lastKnownBases = setOf("gone"), reasons = reasons))

    assertEquals(listOf("poison"), decision.unreadableChanges)
    assertEquals(emptyList(), decision.currentBases)
    assertEquals(emptyList(), decision.datasetFiles)
  }

  @Test
  fun aFutureStampedChangeIsPendingAndBlocksCompaction() {
    val files = listOf(base("b1"), change("c1"))

    val decision = ready(input(files, applied = setOf("b1"), reasons = future("c1")))

    assertEquals(listOf("c1"), decision.unreadableChanges)
    assertEquals(emptyList(), decision.toApply)
    assertEquals(emptyList(), ids(decision.uncoveredChanges))
    assertEquals(listOf("b1"), decision.datasetFiles)
    assertNull(plan(decision))
  }

  @Test
  fun aFutureStampedChangeNeverEntersAFirstBaseManifest() {
    val files = listOf(change("c1"), change("poison"))

    val decision =
        assertIs<ListingDecision.NeedsFirstBase>(
            analyze(input(files, applied = setOf("c1", "poison"), reasons = future("poison")))
        )

    assertEquals(listOf("c1"), decision.manifest)
    assertEquals(emptyList(), decision.toApply)
  }

  @Test
  fun aQuarantinedBaseOfThisDatasetRaisesTheChoiceItsReasonSays() {
    val files = listOf(base("b1"), base("b2"))
    val expected =
        mapOf(
            QuarantineReason.DigestMismatch to ChoiceReason.UnreadableBase,
            QuarantineReason.DecodeFailed to ChoiceReason.UnreadableBase,
            QuarantineReason.UnreadableProperties to ChoiceReason.UnreadableBase,
            QuarantineReason.WrongOwner to ChoiceReason.OtherOwner,
        )

    expected.forEach { (reason, reasonExpected) ->
      val subject = input(files, applied = setOf("b1"), reasons = mapOf("b2" to reason))
      assertEquals(reasonExpected, choice(subject), reason.name)
    }
  }

  @Test
  fun anUnreadableBaseOutranksAnotherOwner() {
    val files =
        listOf(
            base("b1"),
            base("b2"),
            SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base),
        )

    assertEquals(
        ChoiceReason.UnreadableBase,
        choice(input(files, reasons = mapOf("b2" to QuarantineReason.WrongOwner))),
    )
  }

  @Test
  fun aWrongOwnerChangeIsSkippedNotAChoice() {
    val files = listOf(base("b1"), change("c1"))
    val reasons = mapOf("c1" to QuarantineReason.WrongOwner)

    val decision = ready(input(files, applied = setOf("b1"), reasons = reasons))

    assertEquals(listOf("c1"), decision.unreadableChanges)
  }

  private fun readyWithBases(count: Int): ListingDecision.Ready {
    val ids = List(count) { "b" + it.toString().padStart(2, '0') }
    return ready(input(ids.reversed().map { base(it) }, applied = ids.toSet()))
  }

  @Test
  fun nineCurrentBasesWithNoChangesAreDue() {
    assertFalse(compactionDue(readyWithBases(8), baseBytes = 0))
    assertTrue(compactionDue(readyWithBases(9), baseBytes = 0))
  }

  @Test
  fun tenCurrentBasesSupersedeEightFoldTenAndDeleteNoneOfThem() {
    val ids = List(10) { "b" + it.toString().padStart(2, '0') }
    val files = ids.reversed().map { base(it) } + change("c1")

    val plan = plans(ready(input(files, applied = (ids + "c1").toSet())))

    assertEquals(ids.take(8), plan.supersedes)
    assertEquals(ids + "c1", plan.download)
    assertEquals(listOf("c1"), plan.cleanup)
    assertTrue(plan.supersedes.all { it in plan.manifest })
  }

  @Test
  fun theNextRoundSupersedesTheRestAndDeletesTheEightProtectionBases() {
    val ids = List(10) { "b" + it.toString().padStart(2, '0') }
    val superseded = ids.take(8)
    val files = ids.map { base(it) } + base("n1", *superseded.toTypedArray())

    val decision = ready(input(files, applied = (ids + "n1").toSet()))
    val plan = plans(decision)

    assertEquals(listOf("b08", "b09", "n1"), decision.currentBases.sorted())
    assertEquals(superseded, decision.protectionBases.sorted())
    assertEquals(listOf("b08", "b09", "n1"), plan.supersedes)
    assertEquals(superseded, plan.cleanup)
  }

  @Test
  fun noPlanWithoutACurrentBaseEvenWhenOneIsStaged() {
    val decision = ready(input(listOf(change("c1")), applied = setOf("c1"), stagedFileId = "s"))

    assertNull(plan(decision))
  }

  @Test
  fun aPlanIsNeverBuiltWhileSomethingIsToApply() {
    val files = listOf(base("b1"), change("foreign"))

    assertNull(plan(ready(input(files, applied = setOf("b1")))))
  }

  private fun target(vararg files: SyncFile) = joinTarget(files.toList(), SYNC_FILE_FORMAT_VERSION)

  @Test
  fun joinTargetTable() {
    val unreadableBase = SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base)
    val unreadableChange = SyncFile.Unreadable("bad-c", "missing:sha256", SyncFileKind.Change)
    val newer = SyncFile.Unrecognized("n", "future", 2)
    val access = SyncFile.Unrecognized("check", ACCESS_CHECK_KIND, null)

    assertEquals(JoinTarget.Empty, target())
    assertEquals(JoinTarget.Empty, target(access))
    assertEquals(JoinTarget.UpdateRequired, target(newer))
    assertEquals(JoinTarget.UpdateRequired, target(base("b1"), unreadableBase, newer))
    assertEquals(
        JoinTarget.UpdateRequired,
        target(recognized("n1", SyncFileKind.Change, formatVersion = 2)),
    )
    assertEquals(JoinTarget.Unreadable, target(unreadableBase))
    assertEquals(JoinTarget.Unreadable, target(base("b1"), unreadableBase))
    assertEquals(JoinTarget.Unreadable, target(unreadableChange))
    assertEquals(JoinTarget.Dataset(own), target(base("b1"), unreadableChange, access))
    assertEquals(JoinTarget.Dataset(own), target(change("c1")))
    assertEquals(
        JoinTarget.Dataset(lower),
        target(base("b1"), change("c2", dataset = lower), change("c3", dataset = other)),
    )
  }
}
