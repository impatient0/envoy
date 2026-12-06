package com.impatient0.envoy.admin;

import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mission.LiveContactService;
import com.impatient0.envoy.policy.PolicyValidationException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Translates validation, malformed-JSON, and upstream-connector exceptions inside
 * {@code com.impatient0.envoy.admin} into structured {@code {"error":"..."}} HTTP responses.
 */
@RestControllerAdvice(basePackageClasses = AdminAuthController.class)
public class AdminExceptionHandler {

    @ExceptionHandler({PolicyValidationException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> handleValidationError(RuntimeException ex) {
        return errorResponse(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> handleUnreadableBody(HttpMessageNotReadableException ex) {
        return errorResponse(HttpStatus.BAD_REQUEST, "Malformed JSON request body");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, String>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        return errorResponse(HttpStatus.BAD_REQUEST, "Invalid parameter '" + ex.getName() + "'");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, String>> handleMissingParam(MissingServletRequestParameterException ex) {
        return errorResponse(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> handleUnavailableState(IllegalStateException ex) {
        return errorResponse(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
    }

    @ExceptionHandler(TgCadenceToolException.class)
    public ResponseEntity<Map<String, String>> handleUpstreamConnectorError(TgCadenceToolException ex) {
        return errorResponse(HttpStatus.BAD_GATEWAY, ex.getMessage());
    }

    // ADR 0009 §3: Semantic 404 / 409 error envelope with optional machine-readable "code" field.
    @ExceptionHandler(AdminNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(AdminNotFoundException ex) {
        return errorResponse(HttpStatus.NOT_FOUND, ex.getMessage(), ex.code());
    }

    @ExceptionHandler(AdminConflictException.class)
    public ResponseEntity<Map<String, String>> handleConflict(AdminConflictException ex) {
        return errorResponse(HttpStatus.CONFLICT, ex.getMessage(), ex.code());
    }

    @ExceptionHandler(LiveContactService.LiveControlConflictException.class)
    public ResponseEntity<Map<String, String>> handleLiveControlConflict(
            LiveContactService.LiveControlConflictException ex) {
        return errorResponse(HttpStatus.CONFLICT, ex.getMessage(), ex.code());
    }

    private static ResponseEntity<Map<String, String>> errorResponse(HttpStatus status, String message) {
        return errorResponse(status, message, null);
    }

    private static ResponseEntity<Map<String, String>> errorResponse(
            HttpStatus status, String message, String code) {
        String safeMessage = (message == null || message.isBlank()) ? status.getReasonPhrase() : message;
        if (code != null && !code.isBlank()) {
            Map<String, String> body = new LinkedHashMap<>();
            body.put("error", safeMessage);
            body.put("code", code.strip());
            return ResponseEntity.status(status).body(body);
        }
        return ResponseEntity.status(status).body(Map.of("error", safeMessage));
    }
}
