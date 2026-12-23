package io.vasanth.gateway.control.tenant;

import java.net.URI;
import java.util.Comparator;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import reactor.core.publisher.Mono;

/**
 * {@code POST /v1/tenants}.
 *
 * <h2>Validation is explicit here</h2>
 *
 * <p>Functional endpoints have no {@code @Valid}: the annotation is an argument resolver
 * for annotated controllers and does nothing on a {@code HandlerFunction}. Calling the
 * validator by hand is not a workaround, it is the contract - and the alternative,
 * discovering the constraints were never applied because a CHECK constraint rejected the
 * row later, produces a 500 where a 400 belongs.
 *
 * <h2>Why a conflict is an expected outcome, not an error</h2>
 *
 * <p>Provisioning is not idempotent and should not pretend to be: creating a tenant issues
 * a credential, so a retry that silently "succeeded" would mint a second key and return it
 * as though it were the first. A taken tenant id is therefore a 409 the caller must handle,
 * and the database's primary key - not an application pre-check - is what detects it. A
 * {@code SELECT} first would race two concurrent calls and let both through.
 */
@Component
public class TenantHandler {

    private static final Logger log = LoggerFactory.getLogger(TenantHandler.class);

    private final TenantProvisioner provisioner;
    private final Validator validator;

    public TenantHandler(TenantProvisioner provisioner, Validator validator) {
        this.provisioner = provisioner;
        this.validator = validator;
    }

    public Mono<ServerResponse> provision(ServerRequest request) {
        return request.bodyToMono(ProvisionTenantRequest.class)
                .switchIfEmpty(Mono.error(new InvalidRequest("a JSON body is required")))
                .flatMap(this::validated)
                .flatMap(provisioner::provision)
                .flatMap(tenant -> ServerResponse
                        .created(URI.create("/v1/tenants/" + tenant.tenantId()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(tenant))
                .onErrorResume(InvalidRequest.class,
                        error -> problem(HttpStatus.BAD_REQUEST, "invalid_request",
                                error.getMessage()))
                .onErrorResume(DataIntegrityViolationException.class, error -> {
                    // Not logged at WARN with a stack trace: a duplicate id is a client
                    // mistake, and treating it as a server incident buries the real ones.
                    log.debug("provisioning rejected as a duplicate: {}", error.toString());
                    return problem(HttpStatus.CONFLICT, "tenant_exists",
                            "a tenant with that id already exists");
                });
    }

    /** Applies the bean-validation constraints, or fails the chain with their messages. */
    private Mono<ProvisionTenantRequest> validated(ProvisionTenantRequest body) {
        Set<ConstraintViolation<ProvisionTenantRequest>> violations = validator.validate(body);
        if (violations.isEmpty()) {
            return Mono.just(body);
        }
        // Sorted, so the message is stable across runs. An unordered set would make the
        // same bad request produce different text each time, which breaks both tests and
        // anyone trying to grep a support ticket.
        String detail = violations.stream()
                .map(violation -> violation.getPropertyPath() + " " + violation.getMessage())
                .sorted(Comparator.naturalOrder())
                .collect(Collectors.joining("; "));
        return Mono.error(new InvalidRequest(detail));
    }

    private static Mono<ServerResponse> problem(HttpStatus status, String code, String message) {
        return ServerResponse.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ApiError(code, message));
    }

    /**
     * The error body.
     *
     * @param code stable machine-readable token; clients branch on this
     * @param message human explanation, which may change without being a breaking change
     */
    public record ApiError(String code, String message) {
    }

    /** A client-side problem, carrying the text to return. */
    static final class InvalidRequest extends RuntimeException {

        InvalidRequest(String message) {
            // No cause and no stack trace: this is control flow for a 400, and filling in
            // a stack trace for every malformed request is pure cost on a hot path.
            super(message, null, false, false);
        }
    }
}
