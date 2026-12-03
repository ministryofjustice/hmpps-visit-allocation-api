package uk.gov.justice.digital.hmpps.visitallocationapi.integration.events

import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.await
import org.awaitility.kotlin.matches
import org.awaitility.kotlin.untilAsserted
import org.awaitility.kotlin.untilCallTo
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.springframework.http.HttpStatus
import uk.gov.justice.digital.hmpps.visitallocationapi.dto.prisoner.search.AttributeSearchPrisonerDto
import uk.gov.justice.digital.hmpps.visitallocationapi.dto.visit.scheduler.SessionTemplateDto
import uk.gov.justice.digital.hmpps.visitallocationapi.dto.visit.scheduler.SessionTemplateVisitOrderRestrictionType
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.ChangeLogType
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.DomainEventType
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.NegativeVisitOrderStatus
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.RefundEventType
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.VisitOrderHistoryAttributeType.VISIT_ORDER_TYPE_USED
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.VisitOrderHistoryAttributeType.VISIT_REFERENCE
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.VisitOrderHistoryType
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.VisitOrderStatus
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.VisitOrderType
import uk.gov.justice.digital.hmpps.visitallocationapi.enums.nomis.ChangeLogSource
import uk.gov.justice.digital.hmpps.visitallocationapi.integration.wiremock.PrisonApiMockExtension.Companion.prisonApiMockServer
import uk.gov.justice.digital.hmpps.visitallocationapi.integration.wiremock.PrisonerSearchMockExtension.Companion.prisonerSearchMockServer
import uk.gov.justice.digital.hmpps.visitallocationapi.integration.wiremock.VisitSchedulerMockExtension.Companion.visitSchedulerMockServer
import uk.gov.justice.digital.hmpps.visitallocationapi.model.entity.ChangeLog
import uk.gov.justice.digital.hmpps.visitallocationapi.model.entity.NegativeVisitOrder
import uk.gov.justice.digital.hmpps.visitallocationapi.model.entity.PrisonerDetails
import uk.gov.justice.digital.hmpps.visitallocationapi.model.entity.VisitOrder
import uk.gov.justice.digital.hmpps.visitallocationapi.model.entity.VisitOrderHistory
import uk.gov.justice.digital.hmpps.visitallocationapi.model.entity.VisitOrderHistoryAttributes
import uk.gov.justice.hmpps.sqs.countMessagesOnQueue
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.*

@DisplayName("Test for Domain Event Visit Completed")
class DomainEventsVisitCompletedTest : EventsIntegrationTestBase() {

  @Test
  fun `when domain event visit completed is raised, if VO used then VO is refunded`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.visitOrders.add(
      VisitOrder(
        type = VisitOrderType.VO,
        status = VisitOrderStatus.USED,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = visitReference,
        prisoner = dpsPrisoner,
      ),
    )

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.BATCH_PROCESS,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "Random existing changeLog",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(
        visitReference = visitReference,
        voRefund = true,
        isUpdated = false,
      ),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then (first to spy verify calls twice, because at the end of the processing, we raise an event on the same queue which is read but ignored).
    await untilAsserted { verify(domainEventListenerSpy, times(2)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(2)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(1)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(1)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(1)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.filter { it.status == VisitOrderStatus.AVAILABLE }.size).isEqualTo(1)
    assertThat(visitOrders.first { it.type == VisitOrderType.VO }.createdTimestamp.toLocalDate()).isEqualTo(LocalDate.now().minusDays(1))
    assertThat(visitOrders.filter { it.visitReference == visitReference }.size).isEqualTo(0)

    val changeLog = changeLogRepository.findAll().first { it.changeType == ChangeLogType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED }
    assertThat(changeLog.comment).isEqualTo("allocated refunded as $visitReference completed with VO refund set to true")

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(1)
    assertVisitOrderHistory(visitOrderHistoryList[0], prisonerId = prisonerId, comment = null, voBalance = 1, pvoBalance = 0, userName = "SYSTEM", type = VisitOrderHistoryType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED, attributes = mapOf(VISIT_REFERENCE to visitReference, VISIT_ORDER_TYPE_USED to VisitOrderType.VO.name))
  }

  @Test
  fun `when domain event visit completed is raised and session template uses no visit order, then no refund is processed`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"
    val sessionTemplateReference = "session-template-ref"
    val visit = createVisitDto(visitReference, prisonerId, prisonId, sessionTemplateReference)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.visitOrders.add(
      VisitOrder(
        type = VisitOrderType.VO,
        status = VisitOrderStatus.AVAILABLE,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        prisoner = dpsPrisoner,
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    visitSchedulerMockServer.stubGetSessionTemplateByReference(sessionTemplateReference, SessionTemplateDto(SessionTemplateVisitOrderRestrictionType.NONE))
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then
    await untilAsserted { verify(domainEventListenerSpy, times(1)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(1)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(1)).processPrisonerVisitOrderRefund(any(), eq(SessionTemplateVisitOrderRestrictionType.NONE), eq(RefundEventType.VISIT_COMPLETION)) }
    await untilAsserted { verify(changeLogService, times(0)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(0)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders).hasSize(1)
    assertThat(visitOrders.single().status).isEqualTo(VisitOrderStatus.AVAILABLE)
    assertThat(changeLogRepository.findAll().none { it.changeType == ChangeLogType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED }).isTrue()
    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList).hasSize(1)
    assertVisitOrderHistory(visitOrderHistoryList[0], prisonerId = prisonerId, comment = null, voBalance = 1, pvoBalance = 0, userName = "SYSTEM", type = VisitOrderHistoryType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED, attributes = mapOf(VISIT_REFERENCE to visitReference, VISIT_ORDER_TYPE_USED to "NONE"))
  }

  @Test
  fun `when duplicate visit completed events are found and session template uses no visit order, then history is only created once`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"
    val sessionTemplateReference = "session-template-ref"
    val visit = createVisitDto(visitReference, prisonerId, prisonId, sessionTemplateReference)
    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    visitSchedulerMockServer.stubGetSessionTemplateByReference(sessionTemplateReference, SessionTemplateDto(SessionTemplateVisitOrderRestrictionType.NONE))
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()
    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }
    awsSnsClient.publish(publishRequest).get()

    // Then
    await untilAsserted { verify(domainEventListenerSpy, times(2)).processMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(2)).processPrisonerVisitOrderRefund(any(), eq(SessionTemplateVisitOrderRestrictionType.NONE), eq(RefundEventType.VISIT_COMPLETION)) }
    await untilAsserted { verify(changeLogService, times(0)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(0)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }
    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList).hasSize(1)
    assertVisitOrderHistory(visitOrderHistoryList[0], prisonerId = prisonerId, comment = null, voBalance = 0, pvoBalance = 0, userName = "SYSTEM", type = VisitOrderHistoryType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED, attributes = mapOf(VISIT_REFERENCE to visitReference, VISIT_ORDER_TYPE_USED to "NONE"))
  }

  @Test
  fun `when domain event visit completed is raised and session template lookup fails, then message is sent to DLQ`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"
    val sessionTemplateReference = "missing-session-template-ref"
    val visit = createVisitDto(visitReference, prisonerId, prisonId, sessionTemplateReference)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    visitSchedulerMockServer.stubGetSessionTemplateByReference(sessionTemplateReference, null, HttpStatus.INTERNAL_SERVER_ERROR)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then
    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }
    await untilCallTo { domainEventsSqsDlqClient!!.countMessagesOnQueue(domainEventsDlqUrl!!).get() } matches { it == 1 }
    verify(prisonerVisitOrderRefundService, times(0)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any())
    assertThat(visitOrderHistoryRepository.findAll()).isEmpty()
  }

  @Test
  fun `when domain event visit completed is raised, if negative VO used, then negative VO is repaid`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.negativeVisitOrders.add(
      NegativeVisitOrder(
        type = VisitOrderType.VO,
        status = NegativeVisitOrderStatus.USED,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = visitReference,
        prisoner = dpsPrisoner,
      ),
    )

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.BATCH_PROCESS,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "Random existing changeLog",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then (first to spy verify calls twice, because at the end of the processing, we raise an event on the same queue which is read but ignored).
    await untilAsserted { verify(domainEventListenerSpy, times(2)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(2)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(1)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(1)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(1)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.size).isEqualTo(0)

    val negativeVisitOrders = negativeVisitOrderRepository.findAll()
    assertThat(negativeVisitOrders.size).isEqualTo(1)

    val changeLog = changeLogRepository.findAll().first { it.changeType == ChangeLogType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED }
    assertThat(changeLog.comment).isEqualTo("allocated refunded as $visitReference completed with VO refund set to true")
    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(1)
    assertVisitOrderHistory(visitOrderHistoryList[0], prisonerId = prisonerId, comment = null, voBalance = 0, pvoBalance = 0, userName = "SYSTEM", type = VisitOrderHistoryType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED, attributes = mapOf(VISIT_REFERENCE to visitReference, VISIT_ORDER_TYPE_USED to VisitOrderType.VO.name))
  }

  @Test
  fun `when domain event visit completed is raised, if negative VO already repaid, but prisoner has negative balance, then negative VO is removed`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.negativeVisitOrders.add(
      NegativeVisitOrder(
        type = VisitOrderType.VO,
        status = NegativeVisitOrderStatus.REPAID,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = visitReference,
        prisoner = dpsPrisoner,
      ),
    )
    dpsPrisoner.negativeVisitOrders.add(
      NegativeVisitOrder(
        type = VisitOrderType.VO,
        status = NegativeVisitOrderStatus.USED,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = null,
        prisoner = dpsPrisoner,
      ),
    )

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.BATCH_PROCESS,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "Random existing changeLog",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then (first to spy verify calls twice, because at the end of the processing, we raise an event on the same queue which is read but ignored).
    await untilAsserted { verify(domainEventListenerSpy, times(2)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(2)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(1)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(1)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(1)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.size).isEqualTo(0)

    val negativeVisitOrders = negativeVisitOrderRepository.findAll()
    assertThat(negativeVisitOrders.size).isEqualTo(2)
    assertThat(negativeVisitOrders).allMatch { it.status == NegativeVisitOrderStatus.REPAID }

    val changeLog = changeLogRepository.findAll().first { it.changeType == ChangeLogType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED }
    assertThat(changeLog.comment).isEqualTo("allocated refunded as $visitReference completed with VO refund set to true")

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(1)
    assertVisitOrderHistory(visitOrderHistoryList[0], prisonerId = prisonerId, comment = null, voBalance = 0, pvoBalance = 0, userName = "SYSTEM", type = VisitOrderHistoryType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED, attributes = mapOf(VISIT_REFERENCE to visitReference, VISIT_ORDER_TYPE_USED to VisitOrderType.VO.name))
  }

  @Test
  fun `when domain event visit completed is raised, no vo associated with visit can be found, then new vo is created for prisoner`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then (first to spy verify calls twice, because at the end of the processing, we raise an event on the same queue which is read but ignored).
    await untilAsserted { verify(domainEventListenerSpy, times(2)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(2)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(1)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(1)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(1)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.filter { it.status == VisitOrderStatus.AVAILABLE }.size).isEqualTo(1)

    val changeLog = changeLogRepository.findAll().first { it.changeType == ChangeLogType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED }
    assertThat(changeLog.comment).isEqualTo("allocated refunded as $visitReference completed with VO refund set to true")

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(1)
    assertVisitOrderHistory(visitOrderHistoryList[0], prisonerId = prisonerId, comment = null, voBalance = 1, pvoBalance = 0, userName = "SYSTEM", type = VisitOrderHistoryType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED, attributes = mapOf(VISIT_REFERENCE to visitReference, VISIT_ORDER_TYPE_USED to VisitOrderType.VO.name))
  }

  @Test
  fun `when domain event visit completed is raised, but visit-scheduler call fails, then message is sent to DLQ`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.negativeVisitOrders.add(
      NegativeVisitOrder(
        type = VisitOrderType.VO,
        status = NegativeVisitOrderStatus.USED,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = visitReference,
        prisoner = dpsPrisoner,
      ),
    )

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.BATCH_PROCESS,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "Random existing changeLog",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, null, HttpStatus.INTERNAL_SERVER_ERROR)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then
    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }
    await untilCallTo { domainEventsSqsDlqClient!!.countMessagesOnQueue(domainEventsDlqUrl!!).get() } matches { it == 1 }

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(0)
  }

  @Test
  fun `when domain event visit completed is raised, but prison API returns an error, then message is sent to DLQ`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.negativeVisitOrders.add(
      NegativeVisitOrder(
        type = VisitOrderType.VO,
        status = NegativeVisitOrderStatus.USED,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = visitReference,
        prisoner = dpsPrisoner,
      ),
    )

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "Random existing changeLog",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, false, HttpStatus.INTERNAL_SERVER_ERROR)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then
    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }
    await untilCallTo { domainEventsSqsDlqClient!!.countMessagesOnQueue(domainEventsDlqUrl!!).get() } matches { it == 1 }

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(0)
  }

  @Test
  fun `when domain event visit completed is raised, but prison is owned by NOMIS, then no further processing happens`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.negativeVisitOrders.add(
      NegativeVisitOrder(
        type = VisitOrderType.VO,
        status = NegativeVisitOrderStatus.USED,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = visitReference,
        prisoner = dpsPrisoner,
      ),
    )

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "Random existing changeLog",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, false)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then (first to spy verify calls twice, because at the end of the processing, we raise an event on the same queue which is read but ignored).
    await untilAsserted { verify(domainEventListenerSpy, times(1)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(1)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(0)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(0)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(0)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(0)
  }

  @Test
  fun `when domain event visit completed is raised, and prisoner is at maximum VO balance, then no VO is refunded`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.visitOrders.addAll(createVisitOrders(VisitOrderType.VO, 26, dpsPrisoner))

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.BATCH_PROCESS,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "Random existing changeLog",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then (first to spy verify calls twice, because at the end of the processing, we raise an event on the same queue which is read but ignored).
    await untilAsserted { verify(domainEventListenerSpy, times(1)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(1)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(1)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(0)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(0)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.filter { it.status == VisitOrderStatus.AVAILABLE }.size).isEqualTo(26)

    val changeLogCount = changeLogRepository.findAll().count { it.changeType == ChangeLogType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED }
    assertThat(changeLogCount).isEqualTo(0)

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList).hasSize(1)
    assertVisitOrderHistory(visitOrderHistoryList[0], prisonerId = prisonerId, comment = null, voBalance = 26, pvoBalance = 0, userName = "SYSTEM", type = VisitOrderHistoryType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED, attributes = mapOf(VISIT_REFERENCE to visitReference, VISIT_ORDER_TYPE_USED to VisitOrderType.VO.name))
  }

  @Test
  fun `when domain event visit completed is raised, but prisoner is on remand, no processing occurs`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Remand"))
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    await untilAsserted { verify(domainEventListenerSpy, times(1)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(1)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(0)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(0)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(0)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.size).isEqualTo(0)

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(0)
  }

  @Test
  fun `when domain event visit completed is raised, but prisoner is a merged prisoner, no processing occurs`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, null, HttpStatus.NOT_FOUND)
    prisonerSearchMockServer.stubFindMergedPrisonerByIdentifierTypeMerged(prisonerId, listOf(AttributeSearchPrisonerDto("AA123456")), HttpStatus.OK)

    // When
    awsSnsClient.publish(publishRequest).get()

    await untilAsserted { verify(domainEventListenerSpy, times(1)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(1)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(0)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(0)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(0)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.size).isEqualTo(0)

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(0)
  }

  @Test
  fun `when domain event visit completed is raised, and prisoner cannot be found (normal search or merged search), message ends up on DLQ`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, null, HttpStatus.NOT_FOUND)
    prisonerSearchMockServer.stubFindMergedPrisonerByIdentifierTypeMerged(prisonerId, null, HttpStatus.NOT_FOUND)

    // When
    awsSnsClient.publish(publishRequest).get()

    // Then
    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }
    await untilCallTo { domainEventsSqsDlqClient!!.countMessagesOnQueue(domainEventsDlqUrl!!).get() } matches { it == 1 }

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(0)
  }

  @Test
  fun `when domain event visit completed is raised, but refundVo is false, no processing occurs`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.visitOrders.add(
      VisitOrder(
        type = VisitOrderType.VO,
        status = VisitOrderStatus.USED,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = visitReference,
        prisoner = dpsPrisoner,
      ),
    )

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.BATCH_PROCESS,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "Random existing changeLog",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    // refund VO - is set to false
    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = false, isUpdated = false),
    )

    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    await untilAsserted { verify(domainEventListenerSpy, times(1)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(1)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(0)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(0)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(0)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.size).isEqualTo(1)

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(0)
  }

  @Test
  fun `when domain event visit completed is raised for an already refunded visit then no processing occurs`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    var dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())

    dpsPrisoner.visitOrders.add(
      VisitOrder(
        type = VisitOrderType.VO,
        status = VisitOrderStatus.USED,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = visitReference,
        prisoner = dpsPrisoner,
      ),
    )

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.ALLOCATION_REFUNDED_BY_VISIT_CANCELLED,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "allocated refunded as $visitReference cancelled",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    dpsPrisoner = prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    // this record will not be returned as it is before fromDate
    val visitOrderHistory = VisitOrderHistory(prisoner = dpsPrisoner, type = VisitOrderHistoryType.ALLOCATION_REFUNDED_BY_VISIT_COMPLETED, voBalance = 1, pvoBalance = 3, userName = "SYSTEM", createdTimestamp = LocalDateTime.now().minusDays(31))

    visitOrderHistoryRepository.save(visitOrderHistory)

    val visitOrderHistory1Attribute1 = VisitOrderHistoryAttributes(visitOrderHistory = visitOrderHistory, attributeType = VISIT_REFERENCE, attributeValue = visitReference)

    visitOrderHistory.visitOrderHistoryAttributes.add(visitOrderHistory1Attribute1)
    visitOrderHistoryRepository.save(visitOrderHistory)

    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = false),
    )
    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    await untilAsserted { verify(domainEventListenerSpy, times(1)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(1)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(1)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(0)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(0)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.size).isEqualTo(1)

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(1)
  }

  @Test
  fun `when domain event visit completed is raised, but isUpdated is true, no processing occurs`() {
    // Given
    val visitReference = "ab-cd-ef-gh"
    val prisonId = "HEI"
    val prisonerId = "AA123456"

    val visit = createVisitDto(visitReference, prisonerId, prisonId)

    val dpsPrisoner = PrisonerDetails(prisonerId = prisonerId, lastVoAllocatedDate = LocalDate.now(), LocalDate.now())
    dpsPrisoner.visitOrders.add(
      VisitOrder(
        type = VisitOrderType.VO,
        status = VisitOrderStatus.USED,
        createdTimestamp = LocalDateTime.now().minusDays(1),
        visitReference = visitReference,
        prisoner = dpsPrisoner,
      ),
    )

    dpsPrisoner.changeLogs.add(
      ChangeLog(
        changeTimestamp = LocalDateTime.now().minusSeconds(1),
        changeType = ChangeLogType.BATCH_PROCESS,
        changeSource = ChangeLogSource.SYSTEM,
        userId = "SYSTEM",
        comment = "Random existing changeLog",
        prisoner = dpsPrisoner,
        visitOrderBalance = 2,
        privilegedVisitOrderBalance = 1,
        reference = UUID.randomUUID(),
      ),
    )
    prisonerDetailsRepository.saveAndFlush(dpsPrisoner)

    // isUpdated - is set to false
    val domainEvent = createDomainEventJson(
      DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value,
      createVisitCompletedAdditionalInformationJson(visitReference = visitReference, voRefund = true, isUpdated = true),
    )

    val publishRequest = createDomainEventPublishRequest(DomainEventType.VISIT_COMPLETED_EVENT_TYPE.value, domainEvent)

    // And
    visitSchedulerMockServer.stubGetVisitByReference(visitReference, visit)
    prisonerSearchMockServer.stubGetPrisonerById(prisonerId = prisonerId, createPrisonerDto(prisonerId = prisonerId, prisonId = prisonId, inOutStatus = "IN", convictedStatus = "Convicted"))
    prisonApiMockServer.stubGetPrisonEnabledForDps(prisonId, true)

    // When
    awsSnsClient.publish(publishRequest).get()

    await untilAsserted { verify(domainEventListenerSpy, times(1)).processMessage(any()) }
    await untilAsserted { verify(domainEventListenerServiceSpy, times(1)).handleMessage(any()) }
    await untilAsserted { verify(prisonerVisitOrderRefundService, times(0)).processPrisonerVisitOrderRefund(any(), anyOrNull(), any()) }
    await untilAsserted { verify(changeLogService, times(0)).createLogAllocationRefundedByVisitCompleted(any(), any()) }
    await untilAsserted { verify(snsService, times(0)).sendPrisonAllocationAdjustmentCreatedEvent(any()) }

    await untilCallTo { domainEventsSqsClient.countMessagesOnQueue(domainEventsQueueUrl).get() } matches { it == 0 }

    val visitOrders = visitOrderRepository.findAll()
    assertThat(visitOrders.size).isEqualTo(1)

    val visitOrderHistoryList = visitOrderHistoryRepository.findAll()
    assertThat(visitOrderHistoryList.size).isEqualTo(0)
  }
}
