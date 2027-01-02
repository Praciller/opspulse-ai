package com.opspulse.integration.phase6;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.opspulse.importjob.domain.ImportType;
import com.opspulse.integration.support.Phase2ApiIntegrationTestSupport;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
class ImportRoleIntegrationTest extends Phase2ApiIntegrationTestSupport {
    private static final Map<String, Boolean> MAY_CREATE = Map.of(
            "admin@opspulse.demo", true,
            "manager@opspulse.demo", false,
            "operator1@opspulse.demo", true,
            "viewer@opspulse.demo", false);

    @ParameterizedTest
    @EnumSource(ImportType.class)
    void importRolesMatchDirectCreation(ImportType type) throws Exception {
        for (var role : MAY_CREATE.entrySet()) {
            String token = login(role.getKey());

            int direct = createDirectly(type, token);
            int imported = startImport(type, token);

            assertThat(direct != 403).as("%s creates %s directly", role.getKey(), type).isEqualTo(role.getValue());
            assertThat(imported).as("%s imports %s", role.getKey(), type).isEqualTo(role.getValue() ? 202 : 403);
        }
    }

    @Test
    void managerCanStillReadImportHistory() throws Exception {
        assertThat(mockMvc.perform(get("/api/imports")
                        .header("Authorization", "Bearer " + login("manager@opspulse.demo")))
                .andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    private int startImport(ImportType type, String token) throws Exception {
        var file = new MockMultipartFile("file", "import.csv", "text/csv", ("header\n" + UUID.randomUUID()).getBytes());
        return mockMvc.perform(multipart("/api/imports").file(file)
                        .param("type", type.wireValue())
                        .header("Idempotency-Key", "roles-" + UUID.randomUUID())
                        .header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getStatus();
    }

    /** Valid bodies with unknown references: a permitted role gets 201 or 404, a denied one 403. */
    private int createDirectly(ImportType type, String token) throws Exception {
        String id = UUID.randomUUID().toString();
        String path = switch (type) {
            case PRODUCTS -> "/api/products";
            case SUPPLIERS -> "/api/suppliers";
            case ORDERS -> "/api/orders";
            case INVENTORY -> "/api/inventory-movements";
            case PO -> "/api/purchase-orders";
        };
        String body = switch (type) {
            case PRODUCTS -> """
                    {"sku":"%s","name":"Role test","unit":"PCS","currentStock":0,"safetyStock":1,
                     "reorderPoint":1,"cost":1,"sellingPrice":2}""".formatted(id);
            case SUPPLIERS -> """
                    {"name":"Role test","expectedSlaDays":3}""";
            case ORDERS -> """
                    {"orderNumber":"%1$s","customerName":"Role test","expectedShipDate":"2030-01-31",
                     "items":[{"productId":"%1$s","quantity":1,"unitPrice":1}]}""".formatted(id);
            case INVENTORY -> """
                    {"productId":"%s","movementType":"INBOUND","quantity":1,"reason":"Role test"}""".formatted(id);
            case PO -> """
                    {"poNumber":"%1$s","supplierId":"%1$s","expectedDeliveryDate":"2030-01-31",
                     "items":[{"productId":"%1$s","quantity":1,"unitCost":1}]}""".formatted(id);
        };
        int status = mockMvc.perform(post(path).header("Authorization", "Bearer " + token)
                        .contentType("application/json").content(body))
                .andReturn().getResponse().getStatus();
        assertThat(status).isIn(201, 403, 404);
        return status;
    }
}
