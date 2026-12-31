package com.opspulse.integration.phase6;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import com.fasterxml.jackson.databind.JsonNode;
import com.opspulse.importjob.application.port.out.ImportJobRepository;
import com.opspulse.integration.support.Phase2ApiIntegrationTestSupport;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Holds both requests just before the insert, so each has already looked up the key and found nothing. */
@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
class ImportConcurrencyIntegrationTest extends Phase2ApiIntegrationTestSupport {

    @MockitoSpyBean
    private ImportJobRepository jobs;

    @Test
    void concurrentRetriesOfOneImportReturnTheSameJob() throws Exception {
        String key = "race-" + UUID.randomUUID();
        String csv = uniqueCsv();

        List<Reply> replies = race(key, csv, key, csv);

        assertThat(replies).extracting(Reply::status).allMatch(status -> status == 202 || status == 200);
        assertThat(replies.get(0).body().get("id")).isEqualTo(replies.get(1).body().get("id"));
        assertThat(jobCount(key)).isEqualTo(1);
    }

    @Test
    void concurrentReuseOfAKeyForDifferentFilesIsAConflict() throws Exception {
        String key = "race-" + UUID.randomUUID();

        List<Reply> replies = race(key, uniqueCsv(), key, uniqueCsv());

        assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(202, 409);
        assertThat(replies).filteredOn(reply -> reply.status() == 409)
                .allMatch(reply -> "IMPORT_IDEMPOTENCY_KEY_REUSED".equals(reply.body().get("code").asText()));
        assertThat(jobCount(key)).isEqualTo(1);
    }

    @Test
    void concurrentImportsOfOneFileUnderDifferentKeysAreADuplicate() throws Exception {
        String csv = uniqueCsv();

        List<Reply> replies = race("race-" + UUID.randomUUID(), csv, "race-" + UUID.randomUUID(), csv);

        assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(202, 409);
        assertThat(replies).filteredOn(reply -> reply.status() == 409)
                .allMatch(reply -> "IMPORT_DUPLICATE_CONTENT".equals(reply.body().get("code").asText()));
    }

    @Test
    void retryThatMissedTheKeyButFindsTheContentReturnsTheSameJob() throws Exception {
        String token = login("operator1@opspulse.demo");
        String key = "race-" + UUID.randomUUID();
        String csv = uniqueCsv();
        Reply first = startImport(token, key, csv);
        // The other request inserted its job between this request's key lookup and content lookup.
        doReturn(Optional.empty()).when(jobs).findByIdempotencyKey(eq(key));

        Reply second = startImport(token, key, csv);

        assertThat(second.status()).isIn(200, 202);
        assertThat(second.body().get("id")).isEqualTo(first.body().get("id"));
    }

    private List<Reply> race(String firstKey, String firstCsv, String secondKey, String secondCsv) throws Exception {
        String token = login("operator1@opspulse.demo");
        var bothReadyToInsert = new CyclicBarrier(2);
        doAnswer(call -> {
            bothReadyToInsert.await(10, TimeUnit.SECONDS);
            return call.callRealMethod();
        }).when(jobs).save(any());

        var first = CompletableFuture.supplyAsync(() -> startImport(token, firstKey, firstCsv));
        var second = CompletableFuture.supplyAsync(() -> startImport(token, secondKey, secondCsv));
        return List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
    }

    private Reply startImport(String token, String key, String csv) {
        try {
            var response = mockMvc.perform(multipart("/api/imports")
                            .file(new MockMultipartFile(
                                    "file", "import.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8)))
                            .param("type", "products")
                            .header("Idempotency-Key", key)
                            .header("Authorization", "Bearer " + token))
                    .andReturn().getResponse();
            return new Reply(response.getStatus(), objectMapper.readTree(response.getContentAsString()));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private Integer jobCount(String key) {
        return jdbcTemplate.queryForObject(
                "select count(*) from import_jobs where idempotency_key = ?", Integer.class, key);
    }

    private static String uniqueCsv() {
        return "sku,name,safetyStock,reorderPoint,cost,sellingPrice\nRACE-"
                + UUID.randomUUID().toString().substring(0, 8).toUpperCase() + ",Imported,2,3,1,2\n";
    }

    private record Reply(int status, JsonNode body) {}
}
