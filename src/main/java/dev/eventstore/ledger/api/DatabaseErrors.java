package dev.eventstore.ledger.api;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

import java.sql.SQLException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Database down, overloaded or restarted. If the connection broke during commit, the outcome is
 * unknown, so the client must retry with the same Idempotency-Key to find out.
 */
@RestControllerAdvice
class DatabaseErrors {
	private static final Logger log = LoggerFactory.getLogger(DatabaseErrors.class);

	/** Text or a date that PostgreSQL cannot store, such as a zero character or the year 300000. */
	@ExceptionHandler(DataIntegrityViolationException.class)
	ProblemDetail badValue(DataIntegrityViolationException e) {
		if (e.getMostSpecificCause() instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("22")) {
			return ProblemDetail.forStatusAndDetail(BAD_REQUEST, "A value is out of range or has characters that are not allowed");
		}
		throw e;
	}

	@ExceptionHandler({ TransactionException.class, DataAccessResourceFailureException.class,
			TransientDataAccessException.class, RecoverableDataAccessException.class })
	ResponseEntity<ProblemDetail> unavailable(Exception e) {
		log.warn("Database unavailable: {}", e.getMessage());
		return ResponseEntity.status(SERVICE_UNAVAILABLE)
			.header(HttpHeaders.RETRY_AFTER, "1")
			.body(ProblemDetail.forStatusAndDetail(SERVICE_UNAVAILABLE,
					"Database unavailable. Retry with the same Idempotency-Key."));
	}
}
