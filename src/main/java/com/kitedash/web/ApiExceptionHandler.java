package com.kitedash.web;

import com.kitedash.common.Errors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.Map;

/** One place that turns exceptions into {"error": "..."} responses the UI can show as-is. */
@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(Errors.NotLoggedIn.class)
    ResponseEntity<Map<String, String>> notLoggedIn(Errors.NotLoggedIn e) {
        return body(HttpStatus.UNAUTHORIZED, e.getMessage());
    }

    @ExceptionHandler(Errors.KiteApi.class)
    ResponseEntity<Map<String, String>> kite(Errors.KiteApi e) {
        HttpStatus status = e.code == 403 ? HttpStatus.UNAUTHORIZED : HttpStatus.BAD_GATEWAY;
        return body(status, e.getMessage());
    }

    @ExceptionHandler(Errors.BadRequest.class)
    ResponseEntity<Map<String, String>> badRequest(Errors.BadRequest e) {
        return body(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(Errors.Conflict.class)
    ResponseEntity<Map<String, String>> conflict(Errors.Conflict e) {
        return body(HttpStatus.CONFLICT, e.getMessage());
    }

    /** A dashboard tab was closed mid-stream. Nothing to report, and nothing can be written to that response anyway. */
    @ExceptionHandler({IOException.class, AsyncRequestNotUsableException.class})
    void clientGone(Exception e, HttpServletResponse response) {
        log.debug("Client went away: {}", e.getMessage());
    }

    /** A browser asked for a file that does not exist, for example /favicon.ico. That is not an error worth logging. */
    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<Map<String, String>> notFound(NoResourceFoundException e) {
        return body(HttpStatus.NOT_FOUND, "Not found");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, String>> other(Exception e) {
        log.error("Unhandled error", e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "Something went wrong. Check the server log.");
    }

    private static ResponseEntity<Map<String, String>> body(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }
}
