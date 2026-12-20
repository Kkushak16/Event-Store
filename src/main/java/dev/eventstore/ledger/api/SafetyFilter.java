package dev.eventstore.ledger.api;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Limits the size of requests, and tells browsers to run only our own scripts. */
@Component
class SafetyFilter extends OncePerRequestFilter {
	private static final int MAX_BYTES = 64 * 1024;

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		// The API documentation page sets styles from its script.
		String styles = request.getRequestURI().startsWith("/swagger-ui") ? "; style-src 'self' 'unsafe-inline'" : "";
		response.setHeader("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; object-src 'none'; "
				+ "base-uri 'none'; form-action 'self'; frame-ancestors 'none'" + styles);
		response.setHeader("X-Content-Type-Options", "nosniff");
		response.setHeader("Referrer-Policy", "no-referrer");
		if (request.getServletPath().startsWith("/v1/") || request.getServletPath().startsWith("/demo/")) {
			response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store"); // balances and keys
		}
		if (request.getContentLengthLong() > MAX_BYTES) {
			response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
		}
		else if (request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null) {
			response.sendError(HttpServletResponse.SC_LENGTH_REQUIRED); // the size is not known in advance
		}
		else {
			chain.doFilter(request, response);
		}
	}
}
