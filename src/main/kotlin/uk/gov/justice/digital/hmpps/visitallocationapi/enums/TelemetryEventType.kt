package uk.gov.justice.digital.hmpps.visitallocationapi.enums

enum class TelemetryEventType(val telemetryEventName: String) {
  BALANCES_OUT_OF_SYNC("balances-out-of-sync"),
  EMPTY_SYNC_REQUEST("empty-sync-request"),
  VO_CONSUMED_BY_VISIT("allocation-api-vo-consumed-by-visit"),
  VO_REFUNDED_AFTER_VISIT_CANCELLATION("allocation-api-vo-refunded-by-visit-cancelled"),
  VO_REFUNDED_AFTER_VISIT_COMPLETION("allocation-api-vo-refunded-by-visit-completed"),
  VO_ADDED_POST_MERGE("allocation-api-vo-added-post-merge"),
  VO_PRISONER_BALANCE_RESET("allocation-api-vo-prisoner-balance-reset"),
  VO_PRISONER_NEGATIVE_BALANCE_ADMIN_RESET("allocation-api-vo-prisoner-negative-balance-admin-reset"),
  MANUAL_PRISONER_BALANCE_ADJUSTMENT("allocation-api-vo-manual-prisoner-balance-adjustment"),
  PRISON_ALLOCATION_QUEUE_PUBLISH_FAILED("allocation-api-prison-allocation-queue-publish-failed"),
}
