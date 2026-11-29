package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.OperationCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** The live help shows the configured {@code gateway.public-base-url} instead of the documented default. */
@TestPropertySource(properties = "gateway.public-base-url=http://localhost:8090/")
class ApiPublicBaseUrlHttpTest extends ApiHttpTestBase {

    @Test
    void helpIndexAndDetailsUseTheConfiguredBase() {
        RawHttp.Response index = authGet("/api/v1/help");
        assertThat(index.status()).isEqualTo(200);
        assertThat(index.body()).contains("Base: http://localhost:8090/api/v1").doesNotContain(OperationCatalog.BASE_URL);
        assertThat(index.body().lines().count()).isLessThanOrEqualTo(60);
        for (String id : OperationCatalog.ids()) {
            RawHttp.Response detail = authGet("/api/v1/help/" + id);
            assertThat(detail.status()).isEqualTo(200);
            assertThat(detail.body()).as(id).contains("http://localhost:8090/api/v1/").doesNotContain("127.0.0.1:8090");
        }
    }
}
