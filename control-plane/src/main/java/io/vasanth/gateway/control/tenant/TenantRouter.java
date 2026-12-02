package io.vasanth.gateway.control.tenant;

import static org.springframework.web.reactive.function.server.RequestPredicates.POST;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * The control plane's first HTTP route.
 *
 * <p>Authentication comes from {@code ControlPlaneConfig}: every exchange except the probes
 * and the OpenAPI documents requires HTTP basic, so this route inherits admin
 * authentication without declaring anything. That is the right default for a control plane
 * - a new endpoint is protected unless somebody deliberately opens it, rather than the
 * reverse.
 */
@Configuration(proxyBeanMethods = false)
public class TenantRouter {

    @Bean
    public RouterFunction<ServerResponse> tenantRoutes(TenantHandler handler) {
        return route(
                POST("/v1/tenants")
                        .and(RequestPredicates.contentType(MediaType.APPLICATION_JSON)),
                handler::provision);
    }
}
