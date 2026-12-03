package uk.gov.justice.digital.hmpps.visitallocationapi.service.listener.events.additionalinfo

import jakarta.validation.constraints.NotBlank

data class VisitCompletedInfo(
  @field:NotBlank
  val reference: String,

  val visitType: String? = null,

  val voRefund: Boolean,

  val isUpdated: Boolean,
)
