package dev.hookline.api.web;

import dev.hookline.api.ingest.IngestExceptions;
import dev.hookline.api.replay.ReplayService;
import dev.hookline.common.ssrf.InvalidEndpointUrlException;
import jakarta.validation.ConstraintViolationException;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Turns exceptions into {@code application/problem+json} responses (RFC 9457). Spring's base class already does
 * this for its own exceptions (405, 415, ...); the overrides here give Hookline's type URIs and list which fields
 * were invalid.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(NotFoundException.class)
    ProblemDetail notFound(NotFoundException e) {
        return Problems.of(HttpStatus.NOT_FOUND, "not-found", "Not found", e.getMessage());
    }

    /** A malformed id in the path can't match anything: it is simply not found. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ProblemDetail badPathOrQueryValue(MethodArgumentTypeMismatchException e) {
        if (e.getParameter().hasParameterAnnotation(org.springframework.web.bind.annotation.PathVariable.class)) {
            return Problems.of(HttpStatus.NOT_FOUND, "not-found", "Not found", e.getName() + " not found");
        }
        return Problems.of(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request", e.getName() + " is not valid");
    }

    @ExceptionHandler(ConflictException.class)
    ProblemDetail conflict(ConflictException e) {
        return Problems.of(HttpStatus.CONFLICT, "conflict", "Conflict", e.getMessage());
    }

    @ExceptionHandler(InvalidEndpointUrlException.class)
    ProblemDetail invalidUrl(InvalidEndpointUrlException e) {
        ProblemDetail problem = Problems.of(HttpStatus.BAD_REQUEST, "invalid-url", "Endpoint URL refused", e.getMessage());
        problem.setProperty("errors", List.of(Map.of("field", "url", "message", e.getMessage())));
        return problem;
    }

    @ExceptionHandler({Cursor.InvalidCursorException.class, ConstraintViolationException.class})
    ProblemDetail badRequest(RuntimeException e) {
        return Problems.of(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request", e.getMessage());
    }

    @ExceptionHandler(IngestExceptions.PayloadTooLarge.class)
    ProblemDetail payloadTooLarge(IngestExceptions.PayloadTooLarge e) {
        return Problems.of(HttpStatus.CONTENT_TOO_LARGE, "payload-too-large", "Payload too large", e.getMessage());
    }

    @ExceptionHandler(IngestExceptions.InvalidEvent.class)
    ProblemDetail invalidEvent(IngestExceptions.InvalidEvent e) {
        ProblemDetail problem = Problems.of(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request",
                e.field().isEmpty() ? e.getMessage() : e.field() + " " + e.getMessage());
        if (!e.field().isEmpty()) {
            problem.setProperty("errors", List.of(Map.of("field", e.field(), "message", e.getMessage())));
        }
        return problem;
    }

    @ExceptionHandler(IngestExceptions.IdempotencyInProgress.class)
    ResponseEntity<ProblemDetail> idempotencyInProgress(IngestExceptions.IdempotencyInProgress e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).header(HttpHeaders.RETRY_AFTER, "1")
                .body(Problems.of(HttpStatus.CONFLICT, "idempotency-in-progress", "Request in progress", e.getMessage()));
    }

    @ExceptionHandler(IngestExceptions.IdempotencyMismatch.class)
    ProblemDetail idempotencyMismatch(IngestExceptions.IdempotencyMismatch e) {
        return Problems.of(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency-key-reused", "Idempotency key reused",
                e.getMessage());
    }

    @ExceptionHandler(IngestExceptions.PublishFailed.class)
    ResponseEntity<ProblemDetail> publishFailed(IngestExceptions.PublishFailed e) {
        // The cause says why Kafka failed; the payload is never logged.
        log.warn("Event not stored: {}", e.getCause() == null ? "unknown" : e.getCause().toString());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1")
                .body(Problems.of(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "Service unavailable", e.getMessage()));
    }

    @ExceptionHandler(ReplayService.ReplayFailed.class)
    ResponseEntity<ProblemDetail> replayFailed(ReplayService.ReplayFailed e) {
        log.warn("Replay not fully queued: {}", e.getCause() == null ? "unknown" : e.getCause().toString());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1")
                .body(Problems.of(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "Service unavailable", e.getMessage()));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ProblemDetail> databaseUnavailable(DataAccessException e) {
        log.error("Database call failed", e);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(Problems.of(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "Service unavailable",
                        "Try again shortly"));
    }

    /** Invalid request body fields: one entry per field in {@code errors}. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, String>> errors = e.getBindingResult().getFieldErrors().stream()
                .map(f -> Map.of("field", f.getField(), "message", String.valueOf(f.getDefaultMessage())))
                .toList();
        List<Map<String, String>> global = e.getBindingResult().getGlobalErrors().stream()
                .map(g -> Map.of("field", "", "message", String.valueOf(g.getDefaultMessage())))
                .toList();
        ProblemDetail problem = Problems.of(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request",
                "The request body has invalid fields");
        problem.setProperty("errors", errors.isEmpty() ? global : errors);
        return ResponseEntity.badRequest().body(problem);
    }

    /** Invalid query or path parameters validated with constraint annotations. */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, String>> errors = e.getParameterValidationResults().stream()
                .flatMap(r -> r.getResolvableErrors().stream().map(err -> Map.of(
                        "field", String.valueOf(r.getMethodParameter().getParameterName()),
                        "message", String.valueOf(err.getDefaultMessage()))))
                .toList();
        ProblemDetail problem = Problems.of(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request",
                "The request has invalid parameters");
        problem.setProperty("errors", errors);
        return ResponseEntity.badRequest().body(problem);
    }

    /** Body is not JSON, or a field has the wrong type. Jackson's message can echo input, so it is not returned. */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return ResponseEntity.badRequest().body(Problems.of(HttpStatus.BAD_REQUEST, "invalid-request",
                "Invalid request", "The request body is not valid JSON or has fields of the wrong type"));
    }
}
