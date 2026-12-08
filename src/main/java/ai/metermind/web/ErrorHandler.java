package ai.metermind.web;

import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Every error has the same shape: code, message, correlationId. */
@RestControllerAdvice
public class ErrorHandler extends ResponseEntityExceptionHandler {
    public record ErrorBody(String code, String message, String correlationId) {}

    private static ErrorBody body(String code, String message) {
        return new ErrorBody(code, message, MDC.get(CorrelationIdFilter.KEY));
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Object> api(ApiException e) {
        return ResponseEntity.status(e.status()).body(body(e.code(), e.getMessage()));
    }

    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<Object> unauthenticated(AuthenticationException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body("UNAUTHENTICATED", "Authentication is required"));
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Object> forbidden(AccessDeniedException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body("FORBIDDEN", "You may not perform this action"));
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception e, Object ignored, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        String code = status.value() == 400 ? "INVALID_REQUEST" : status.value() == 404 ? "NOT_FOUND" : "REQUEST_FAILED";
        return ResponseEntity.status(status).headers(headers).body(body(code, "The request could not be processed"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unexpected(Exception e) {
        LoggerFactory.getLogger(getClass()).error("Unhandled error", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body("INTERNAL_ERROR", "Unexpected error"));
    }
}
