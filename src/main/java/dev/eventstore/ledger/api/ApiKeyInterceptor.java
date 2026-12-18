package dev.eventstore.ledger.api;

import static org.springframework.http.HttpStatus.UNAUTHORIZED;

import dev.eventstore.ledger.store.Clients;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Every /v1 request needs an "Authorization: Bearer" header with an API key. */
@Component
class ApiKeyInterceptor implements HandlerInterceptor, WebMvcConfigurer {
	private static final String PREFIX = "Bearer ";

	private final Clients clients;

	ApiKeyInterceptor(Clients clients) {
		this.clients = clients;
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(this).addPathPatterns("/v1/**");
	}

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		String header = request.getHeader(HttpHeaders.AUTHORIZATION);
		if (header == null || !header.startsWith(PREFIX)) {
			throw new ResponseStatusException(UNAUTHORIZED, "Missing API key");
		}
		request.setAttribute("caller", clients.authenticate(header.substring(PREFIX.length()))
			.orElseThrow(() -> new ResponseStatusException(UNAUTHORIZED, "Unknown API key")));
		return true;
	}
}
