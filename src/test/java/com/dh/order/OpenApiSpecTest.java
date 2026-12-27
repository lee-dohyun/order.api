package com.dh.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.servers.Server;

/**
 * 코드에서 만든 OpenAPI 스펙과 커밋된 {@code docs/openapi.json} 이 같은지 본다(gateway#442).
 *
 * <p>API 를 바꿔서 실패했다면 {@code ./gradlew updateOpenApi} 로 다시 만들어 같은 PR 에 커밋한다.
 * 저장소가 공개이므로 서비스 간 내부 경로({@code /internal/**})는 싣지 않는다.
 */
@SpringBootTest(properties = {
        "springdoc.paths-to-exclude=/internal/**",
        // 경로·스키마를 이름순으로 내보내 같은 코드면 항상 같은 파일이 나오게 한다.
        "springdoc.writer-with-order-by-keys=true",
        "springdoc.writer-with-default-pretty-printer=true"})
@Testcontainers
class OpenApiSpecTest {

    private static final Path SPEC = Path.of("docs", "openapi.json");

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withStartupTimeout(Duration.ofMinutes(3));
    @TestConfiguration
    static class SpecConfig {

        @Bean
        OpenAPI specInfo() {
            return new OpenAPI()
                    .info(new Info().title("order.api").version("v0").description("주문·결제·배송 API"))
                    .servers(List.of(new Server().url("/")));
        }

        /** 기본값은 같은 메서드 이름에 발견 순서대로 _1, _2 를 붙인다. API 하나를 더하면 남의 id 까지 밀리므로 컨트롤러 이름을 붙인다. */
        @Bean
        OperationCustomizer stableOperationId() {
            return (operation, handler) -> operation.operationId(
                    handler.getBeanType().getSimpleName().replaceFirst("Controller$", "")
                            + "_" + handler.getMethod().getName());
        }
    }

    @Autowired
    private WebApplicationContext context;

    @Test
    void 커밋된_스펙이_코드와_같다() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        String generated = new String(mvc.perform(get("/v3/api-docs")).andReturn()
                .getResponse().getContentAsByteArray(), StandardCharsets.UTF_8).strip() + "\n";

        JsonNode spec = new ObjectMapper().readTree(generated);
        assertThat(spec.path("openapi").asText()).startsWith("3.");
        assertThat(spec.path("paths").fieldNames()).toIterable().isNotEmpty()
                .noneMatch(path -> path.startsWith("/internal"));

        List<String> operationIds = spec.findValuesAsText("operationId");
        assertThat(operationIds).doesNotHaveDuplicates();

        if (Boolean.getBoolean("openapi.update")) {
            Files.writeString(SPEC, generated);
        }
        assertThat(SPEC).as("스펙이 없다. ./gradlew updateOpenApi 로 만든다").exists();
        assertThat(generated).as("docs/openapi.json 이 코드와 다르다. ./gradlew updateOpenApi 로 다시 만들어 커밋한다")
                .isEqualTo(Files.readString(SPEC));
    }
}
