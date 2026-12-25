package br.com.economize.config;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpRequest;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponse;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;

import java.net.URI;
import java.util.List;

/**
 * O Jackson 3 mudou estes padrões. Com os antigos, o JSON sai com os mesmos
 * bytes e na mesma ordem, e a entrada aceita o que já aceitava.
 */
@Configuration
public class HttpJsonConfig {

    @Bean
    JsonMapperBuilderCustomizer httpJsonContract() {
        return builder -> builder
                .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, MapperFeature.FIX_FIELD_NAME_UPPER_CASE_PREFIX)
                .enable(MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS, MapperFeature.USE_GETTERS_AS_SETTERS)
                .disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING, EnumFeature.READ_ENUMS_USING_TO_STRING)
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .addMixIn(PageImpl.class, PageOrder.class)
                .addMixIn(PageRequest.class, PageRequestOrder.class)
                .addMixIn(Sort.class, SortOrder.class);
    }

    /** O Spring 7 deixou de preencher o {@code instance} do ProblemDetail. */
    @Bean
    WebFluxConfigurer problemInstance() {
        return new WebFluxConfigurer() {
            @Override
            public void addErrorResponseInterceptors(List<ErrorResponse.Interceptor> interceptors) {
                interceptors.add(new InstanceFiller());
            }
        };
    }

    // Sem ordem escrita, a destes tipos do Spring Data muda de uma JVM para outra
    @JsonPropertyOrder({"content", "pageable", "last", "totalElements", "totalPages", "size", "number", "sort",
            "first", "numberOfElements", "empty"})
    private interface PageOrder {
    }

    @JsonPropertyOrder({"pageNumber", "pageSize", "sort", "offset", "paged", "unpaged"})
    private interface PageRequestOrder {
    }

    @JsonPropertyOrder({"sorted", "empty", "unsorted"})
    private interface SortOrder {
    }

    private static final class InstanceFiller implements ErrorResponse.Interceptor {

        @Override
        public void handleError(ProblemDetail detail, ErrorResponse errorResponse) {
            // o caminho só chega na variante com a requisição
        }

        @Override
        public void handleError(ProblemDetail detail, ErrorResponse errorResponse, HttpRequest request) {
            if (detail.getInstance() == null) {
                detail.setInstance(URI.create(request.getURI().getRawPath()));
            }
        }
    }
}
