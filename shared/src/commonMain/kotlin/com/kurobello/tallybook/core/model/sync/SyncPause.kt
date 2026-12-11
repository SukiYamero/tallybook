package com.kurobello.tallybook.core.model.sync

/** Why a dataset stopped publishing on its own; the absence of a pause is `null`. */
enum class SyncPause(val code: String) {
  UpdateRequired("update_required"),
  ChoiceRequired("choice_required"),
  BackupsMissing("backups_missing"),
  TooLarge("too_large"),
  CouldNotVerify("could_not_verify"),
  CheckDate("check_date"),
  DriveFull("drive_full"),
}
