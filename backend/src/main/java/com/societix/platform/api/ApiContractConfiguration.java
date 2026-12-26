package com.societix.platform.api;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The OpenAPI contract (SOC-7), built from the controllers and served at
 * {@code /api/v1/openapi.json} to signed-in callers. {@code docs/api/openapi.json} is the same
 * document, and a test fails when the two differ.
 */
@Configuration(proxyBeanMethods = false)
class ApiContractConfiguration {

    private static final String BEARER = "firebaseIdToken";
    private static final String PROBLEM = "Problem";

    @Bean
    OpenAPI societixApi() {
        return new OpenAPI()
                .info(new Info().title("Societix API").version("v1").description(
                        "The versioned HTTP API. Rules for errors, paging, idempotency and versions are in"
                                + " docs/api/conventions.md."))
                // A relative server, so the document is the same wherever the application runs.
                .servers(List.of(new Server().url("/")))
                .components(new Components()
                        .addSecuritySchemes(BEARER, new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer")
                                .bearerFormat("JWT").description("A Firebase ID token for a society membership."))
                        .addSchemas(PROBLEM, problem()))
                .addSecurityItem(new SecurityRequirement().addList(BEARER));
    }

    /**
     * Names an operation after its controller and method. The default name is the method name with
     * a counter, which changes for unrelated endpoints whenever a method of the same name is added.
     */
    @Bean
    OperationCustomizer stableOperationIds() {
        return (operation, handler) -> operation.operationId(
                handler.getBeanType().getSimpleName() + "_" + handler.getMethod().getName());
    }

    /** Every operation can answer with the problem body of docs/api/conventions.md section 5. */
    @Bean
    OpenApiCustomizer problemResponses() {
        ApiResponse failure = new ApiResponse().description("Any failure, as an RFC 9457 problem with a Societix code.")
                .content(new Content().addMediaType("application/problem+json",
                        new MediaType().schema(new Schema<>().$ref("#/components/schemas/" + PROBLEM))));
        return api -> api.getPaths().values().forEach(path -> path.readOperations().forEach(
                operation -> operation.getResponses().addApiResponse("default", failure)));
    }

    private static Schema<?> problem() {
        Schema<?> fieldError = new ObjectSchema().addProperty("field", new StringSchema())
                .addProperty("message", new StringSchema());
        return new ObjectSchema()
                .addProperty("type", new StringSchema())
                .addProperty("title", new StringSchema())
                .addProperty("status", new IntegerSchema())
                .addProperty("detail", new StringSchema())
                .addProperty("instance", new StringSchema())
                .addProperty("code", new StringSchema().description("For example SOC-409-STALE-VERSION."))
                .addProperty("traceId", new StringSchema())
                .addProperty("errors", new ArraySchema().items(fieldError));
    }
}
