package com.fixforward.quotation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.fixforward.quotation.api.QuotationAnalysisResponse;
import com.fixforward.quotation.service.QuotationAiClient;
import com.fixforward.quotation.service.QuotationAiServiceException;
import com.fixforward.quotation.service.QuotationInternalServiceClient;
import com.fixforward.quotation.repo.QuotationOutboxRepository;

@SpringBootTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop", "JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", "quotation.outbox.publisher.enabled=false"})
@AutoConfigureMockMvc
class QuotationApiIntegrationTests {
    private static final UUID CUSTOMER_ID = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final UUID PROVIDER_ONE = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID PROVIDER_TWO = UUID.fromString("33333333-3333-4333-8333-333333333333");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired QuotationOutboxRepository outboxRepository;
    @MockitoBean QuotationAiClient aiClient;
    @MockitoBean QuotationInternalServiceClient internalClient;

    @BeforeEach
    void configureAuthoritativeRepairRequestAndMatching() {
        when(internalClient.getReadyRepairRequest(any())).thenAnswer(invocation -> {
            UUID id = invocation.getArgument(0);
            return new QuotationInternalServiceClient.RepairRequestContext(id, CUSTOMER_ID, "READY_FOR_MATCHING");
        });
        doNothing().when(internalClient).requireMatchedProvider(any(), any());
        when(internalClient.resolveProviderId(any())).thenAnswer(invocation -> UUID.fromString(invocation.getArgument(0)));
    }

    @Test
    void completeQuotationLifecyclePersistsAndComparesQuotes() throws Exception {
        String repairId = "11111111-1111-4111-8111-111111111111";
        String firstId = createQuotation(repairId, PROVIDER_ONE);
        String secondId = createQuotation(repairId, PROVIDER_TWO);

        mvc.perform(get("/api/v1/quotations/" + firstId).with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subtotal").value(165.0))
                .andExpect(jsonPath("$.tax").value(33.0))
                .andExpect(jsonPath("$.total").value(198.0))
                .andExpect(jsonPath("$.items.length()").value(2));

        mvc.perform(get("/api/v1/quotations").param("repairRequestId", repairId).with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        mvc.perform(post("/api/v1/quotations/" + firstId + "/accept").with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        mvc.perform(post("/api/v1/quotations/" + secondId + "/accept").with(customer()))
                .andExpect(status().isConflict());

        mvc.perform(get("/api/v1/quotations/" + firstId).with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
        mvc.perform(get("/api/v1/quotations/" + secondId).with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        var acceptedOutboxEvent = outboxRepository.findAll().stream()
                .filter(event -> event.getAggregateId().equals(UUID.fromString(firstId)))
                .findFirst()
                .orElseThrow();
        JsonNode acceptedEvent = objectMapper.readTree(acceptedOutboxEvent.getPayload());
        org.junit.jupiter.api.Assertions.assertEquals(1, outboxRepository.countByAggregateId(UUID.fromString(firstId)));
        org.junit.jupiter.api.Assertions.assertEquals(acceptedOutboxEvent.getEventId().toString(),
                acceptedEvent.get("eventId").asText());
        org.junit.jupiter.api.Assertions.assertEquals("QuotationAccepted", acceptedEvent.get("eventType").asText());
        org.junit.jupiter.api.Assertions.assertEquals(1, acceptedEvent.get("schemaVersion").intValue());
        org.junit.jupiter.api.Assertions.assertEquals(firstId, acceptedEvent.get("quotationId").asText());
        org.junit.jupiter.api.Assertions.assertEquals(repairId, acceptedEvent.get("repairRequestId").asText());
        org.junit.jupiter.api.Assertions.assertFalse(acceptedEvent.has("customerId"));
        org.junit.jupiter.api.Assertions.assertFalse(acceptedEvent.has("providerId"));
    }

    @Test
    void rejectsInvalidCreateRequestAndReturnsNotFoundForUnknownQuotation() throws Exception {
        mvc.perform(post("/api/v1/quotations").with(provider(PROVIDER_ONE))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"currency\":\"EURO\",\"items\":[]}"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/v1/quotations/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").with(customer()))
                .andExpect(status().isNotFound());
    }

    @Test
    void analysisEndpointPersistsAiResponseAndReturnsGatewayErrorOnProviderFailure() throws Exception {
        String quotationId = createQuotation("44444444-4444-4444-8444-444444444444", PROVIDER_ONE);
        when(aiClient.analyze(any())).thenReturn(new QuotationAnalysisResponse(
                "Summary", "Price assessment", "Value assessment", List.of(),
                List.of("Confirm warranty"), "Ask provider", "Advisory only"));

        mvc.perform(post("/api/v1/quotations/" + quotationId + "/analysis").with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.aiAnalysis").value(org.hamcrest.Matchers.containsString("Summary")));

        when(aiClient.analyze(any())).thenThrow(new QuotationAiServiceException("upstream unavailable"));
        mvc.perform(post("/api/v1/quotations/" + quotationId + "/analysis").with(customer()))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("AI quotation analysis is currently unavailable."));
    }

    @Test
    void providerCannotReadAnotherProvidersQuotationOrChangeItsStatus() throws Exception {
        String quotationId = createQuotation("77777777-7777-4777-8777-777777777777", PROVIDER_ONE);
        mvc.perform(get("/api/v1/quotations/" + quotationId).with(provider(PROVIDER_TWO)))
                .andExpect(status().isNotFound());
        mvc.perform(patch("/api/v1/quotations/" + quotationId + "/status").with(provider(PROVIDER_TWO))
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void customerCannotReadOrAcceptAnotherCustomersQuotation() throws Exception {
        String quotationId = createQuotation("88888888-8888-4888-8888-888888888888", PROVIDER_ONE);
        RequestPostProcessor otherCustomer = SecurityMockMvcRequestPostProcessors.jwt()
                .jwt(jwt -> jwt.claim("userId", UUID.randomUUID().toString()).claim("roles", List.of("ROLE_CUSTOMER")) )
                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
        mvc.perform(get("/api/v1/quotations/" + quotationId).with(otherCustomer))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/quotations/" + quotationId + "/accept").with(otherCustomer))
                .andExpect(status().isNotFound());
    }


    @Test
    void acceptedSnapshotIsAvailableOnlyToTheDedicatedInternalScope() throws Exception {
        String quotationId = createQuotation("99999999-9999-4999-8999-999999999999", PROVIDER_ONE);
        mvc.perform(get("/api/v1/internal/quotations/" + quotationId + "/accepted-snapshot")
                .with(SecurityMockMvcRequestPostProcessors.jwt()
                        .authorities(new SimpleGrantedAuthority("SCOPE_quotation.accepted.read"))))
                .andExpect(status().isConflict());

        mvc.perform(post("/api/v1/quotations/" + quotationId + "/accept").with(customer()))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/internal/quotations/" + quotationId + "/accepted-snapshot")
                .with(SecurityMockMvcRequestPostProcessors.jwt()
                        .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"))))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/v1/internal/quotations/" + quotationId + "/accepted-snapshot")
                .with(SecurityMockMvcRequestPostProcessors.jwt()
                        .authorities(new SimpleGrantedAuthority("SCOPE_quotation.accepted.read"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.quotationId").value(quotationId))
                .andExpect(jsonPath("$.customerId").value(CUSTOMER_ID.toString()))
                .andExpect(jsonPath("$.providerId").value(PROVIDER_ONE.toString()))
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }

    private String createQuotation(String repairId, UUID providerId) throws Exception {
        String body = """
                {
                  "repairRequestId":"%s",
                  "currency":"EUR",
                  "items":[
                    {"kind":"PART","description":"Replacement pump","quantity":1,"unitPrice":120},
                    {"kind":"LABOUR","description":"Installation","quantity":1,"unitPrice":45}
                  ]
                }
                """.formatted(repairId);
        String response = mvc.perform(post("/api/v1/quotations").with(provider(providerId))
                .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerId").value(CUSTOMER_ID.toString()))
                .andExpect(jsonPath("$.providerId").value(providerId.toString()))
                .andExpect(jsonPath("$.total").value(198.0))
                .andReturn().getResponse().getContentAsString();
        JsonNode json = objectMapper.readTree(response);
        return json.get("id").asText();
    }

    private static RequestPostProcessor customer() {
        return SecurityMockMvcRequestPostProcessors.jwt()
                .jwt(jwt -> jwt.claim("userId", CUSTOMER_ID.toString()).claim("roles", List.of("ROLE_CUSTOMER")) )
                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
    }

    private static RequestPostProcessor provider(UUID providerId) {
        return SecurityMockMvcRequestPostProcessors.jwt()
                .jwt(jwt -> jwt.tokenValue(providerId.toString()).claim("userId", providerId.toString()).claim("roles", List.of("ROLE_PROVIDER")) )
                .authorities(new SimpleGrantedAuthority("ROLE_PROVIDER"));
    }
}
