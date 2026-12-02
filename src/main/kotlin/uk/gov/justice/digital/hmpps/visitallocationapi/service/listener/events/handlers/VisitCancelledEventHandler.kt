package uk.gov.justice.digital.hmpps.visitallocationapi.service.listener.events.handlers

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.RefundEventType
import uk.gov.justice.digital.hmpps.visitallocationapi.service.PrisonService
import uk.gov.justice.digital.hmpps.visitallocationapi.service.listener.events.DomainEvent
import uk.gov.justice.digital.hmpps.visitallocationapi.service.listener.events.additionalinfo.VisitCancelledInfo
import uk.gov.justice.digital.hmpps.visitallocationapi.utils.VisitEventHandlerUtil

@Service
class VisitCancelledEventHandler(
  @param:Qualifier("objectMapper")
  private val objectMapper: ObjectMapper,
  private val prisonService: PrisonService,
  private val visitEventHandlerUtil: VisitEventHandlerUtil,
) : DomainEventHandler {

  companion object {
    val LOG: Logger = LoggerFactory.getLogger(this::class.java)
  }

  override fun handle(domainEvent: DomainEvent) {
    LOG.info("VisitCancelledEventHandler called for event prison.visit-cancelled")
    val additionalInfo = objectMapper.readValue(domainEvent.additionalInformation, VisitCancelledInfo::class.java)

    if (additionalInfo.visitType == "SOCIAL_VIDEO") {
      LOG.info("Visit {} is SOCIAL_VIDEO, skipping processing", additionalInfo.reference)
      return
    }

    LOG.info("Getting visit using reference - ${additionalInfo.reference}")
    val visit = visitEventHandlerUtil.getVisitByReference(additionalInfo.reference)
    val prisoner = visitEventHandlerUtil.getPrisonerOrHandleMergedPrisoner(visit.prisonerId) ?: return

    if (prisonService.getPrisonEnabledForDpsByCode(prisoner.prisonId)) {
      LOG.info("Prisoner ${prisoner.prisonerId} is in ${prisoner.prisonId} which is enabled for DPS, processing prison.visit-cancelled event")
      visitEventHandlerUtil.refundVo(prisoner, visit, RefundEventType.VISIT_CANCELLATION)
    } else {
      LOG.info("Prison ${prisoner.prisonId} is not enabled for DPS, skipping processing")
    }
  }
}
