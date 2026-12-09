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
  private val other = DatasetId.parse("ds-other")!!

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
      knownManifests: Map<String, Set<String>> = emptyMap(),
      lastKnownBases: Set<String> = emptySet(),
      stagedFileId: String? = null,
  ) =
      ListingInput(
          files = files,
          datasetId = own,
          applied = applied,
          quarantined = quarantined,
          knownManifests = knownManifests,
          lastKnownBases = lastKnownBases,
          stagedFileId = stagedFileId,
          maxFormatVersion = SYNC_FILE_FORMAT_VERSION,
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
            base("b-other", dataset = other),
            SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base),
        )

    assertIs<ListingDecision.UpdateRequired>(
        analyze(input(files, lastKnownBases = setOf("gone"), quarantined = setOf("bad")))
    )
  }

  @Test
  fun aFileOfAnotherDatasetRequiresAChoice() {
    val files = listOf(base("b1"), base("x", dataset = other))

    assertEquals(ChoiceReason.OtherDataset, choice(input(files, applied = setOf("b1"))))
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
  fun anotherDatasetOutranksAnUnreadableBase() {
    val files =
        listOf(
            base("x", dataset = other),
            SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base),
        )

    assertEquals(ChoiceReason.OtherDataset, choice(input(files)))
  }

  @Test
  fun aChoiceOutranksMissingBases() {
    val files = listOf(base("x", dataset = other))

    assertEquals(ChoiceReason.OtherDataset, choice(input(files, lastKnownBases = setOf("gone"))))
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
  fun anUnappliedFileOfThisDatasetIsNotYetMergeable() {
    val files = listOf(base("b1"), change("c1"))

    assertEquals(ChoiceReason.NotYetMergeable, choice(input(files, applied = setOf("b1"))))
  }

  @Test
  fun anUnappliedFileOutranksTheFirstBase() {
    assertEquals(ChoiceReason.NotYetMergeable, choice(input(listOf(change("their-change")))))
  }

  @Test
  fun aQuarantinedUnappliedFileDoesNotBlockMerging() {
    val files = listOf(base("b1"), change("c1"))

    val decision = ready(input(files, applied = setOf("b1"), quarantined = setOf("c1")))

    assertEquals(listOf("c1"), decision.unreadableChanges)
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
        ListingDecision.NeedsFirstBase(listOf("c1", "c2")),
        analyze(input(files, applied = setOf("c1", "c2"))),
    )
  }

  @Test
  fun anEmptyListingWithNothingKnownNeedsAnEmptyFirstBase() {
    assertEquals(ListingDecision.NeedsFirstBase(emptyList()), analyze(input()))
  }

  @Test
  fun aFirstBaseNeverNamesAFileThisDatabaseDidNotApply() {
    val files = listOf(change("mine"), change("quarantined"))

    val decision =
        analyze(input(files, applied = setOf("mine", "gone"), quarantined = setOf("quarantined")))

    assertEquals(ListingDecision.NeedsFirstBase(listOf("mine")), decision)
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
    assertEquals(ListingDecision.NeedsFirstBase(emptyList()), analyze(input()))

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
  fun moreThanEightCurrentBasesHaveNoPlan() {
    fun decisionWith(bases: Int): ListingDecision.Ready {
      val ids = List(bases) { "b$it" }
      return ready(input(ids.map { base(it) }, applied = ids.toSet()))
    }

    assertIs<CompactionPlan>(plan(decisionWith(8)))
    assertNull(plan(decisionWith(9)))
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
}
