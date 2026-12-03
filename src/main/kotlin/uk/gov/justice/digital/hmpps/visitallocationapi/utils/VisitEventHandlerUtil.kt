package uk.gov.justice.digital.hmpps.visitallocationapi.utils

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.client.WebClientResponseException
import uk.gov.justice.digital.hmpps.visitallocationapi.clients.PrisonerSearchClient
import uk.gov.justice.digital.hmpps.visitallocationapi.clients.VisitSchedulerClient
import uk.gov.justice.digital.hmpps.visitallocationapi.dto.prisoner.search.PrisonerDto
import uk.gov.justice.digital.hmpps.visitallocationapi.dto.visit.scheduler.SessionTemplateVisitOrderRestrictionType
import uk.gov.justice.digital.hmpps.visitallocationapi.dto.visit.scheduler.VisitDto
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.RefundEventType
import uk.gov.justice.digital.hmpps.visitallocationapi.service.ChangeLogService
import uk.gov.justice.digital.hmpps.visitallocationapi.service.PrisonerVisitOrderRefundService
import uk.gov.justice.digital.hmpps.visitallocationapi.service.SnsService

@Service
class VisitEventHandlerUtil(
  private val visitSchedulerClient: VisitSchedulerClient,
  private val prisonerSearchClient: PrisonerSearchClient,
  private val prisonerVisitOrderRefundService: PrisonerVisitOrderRefundService,
  private val snsService: SnsService,
  private val changeLogService: ChangeLogService,
) {
  companion object {
    val LOG: Logger = LoggerFactory.getLogger(this::class.java)
    const val CONVICTED = "Convicted"
  }

  fun getVisitByReference(reference: String) = visitSchedulerClient.getVisitByReference(reference)

  fun getPrisonerById(prisonerId: String) = prisonerSearchClient.getPrisonerById(prisonerId)

  fun getVisitOrderRestriction(visit: VisitDto): SessionTemplateVisitOrderRestrictionType? = visit.sessionTemplateReference
    ?.let { sessionTemplateReference -> visitSchedulerClient.getSessionTemplateByReference(sessionTemplateReference).visitOrderRestriction }

  fun getPrisonerOrHandleMergedPrisoner(prisonerId: String): PrisonerDto? {
    try {
      return prisonerSearchClient.getPrisonerById(prisonerId)
    } catch (e: WebClientResponseException) {
      if (e.statusCode.value() != 404) {
        throw e
      }

      LOG.info("Prisoner $prisonerId not found in prisoner search, checking for merged prisoner")

      val mergedPrisoner = prisonerSearchClient.findMergedPrisonerByIdentifierTypeMerged(prisonerId)
      if (!(mergedPrisoner.content.isNullOrEmpty())) {
        LOG.info("Merged prisoner found for $prisonerId, prisoner-search returned ${mergedPrisoner.content}, skipping processing event")
        return null
      } else {
        LOG.info("No merged prisoner found for $prisonerId, reached illegal state - throwing exception")
        throw IllegalStateException("No merged prisoner found for $prisonerId")
      }
    }
  }

  fun refundVo(prisoner: PrisonerDto, visit: VisitDto, refundEventType: RefundEventType) {
    if (prisoner.convictedStatus == CONVICTED) {
      val visitOrderRestriction = getVisitOrderRestriction(visit)
      val changeLogReference = prisonerVisitOrderRefundService.processPrisonerVisitOrderRefund(visit, visitOrderRestriction, refundEventType)

      if (changeLogReference != null) {
        val changeLog = changeLogService.findChangeLogForPrisonerByReference(visit.prisonerId, changeLogReference)
        if (changeLog != null) {
          snsService.sendPrisonAllocationAdjustmentCreatedEvent(changeLog)
        }
      }
    } else {
      LOG.info("Prisoner ${prisoner.prisonerId} is on Remand, no processing needed")
    }
  }
}
