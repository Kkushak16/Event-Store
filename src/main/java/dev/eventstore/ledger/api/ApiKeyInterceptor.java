package dev.eventstore.ledger.api;

import static org.springframework.http.HttpStatus.UNAUTHORIZED;

import dev.eventstore.ledger.store.Client;
import dev.eventstore.ledger.store.Clients;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Every /v1 request needs an "Authorization: Bearer" header with an API key. All requests are limited. */
@Component
class ApiKeyInterceptor implements HandlerInterceptor, WebMvcConfigurer {
	private static final String PREFIX = "Bearer ";

	private final Clients clients;
	private final RateLimiter limiter;
	private final double perSecond;

	ApiKeyInterceptor(Clients clients, RateLimiter limiter, @Value("${ledger.rate-limit-per-second}") double perSecond) {
		this.clients = clients;
		this.limiter = limiter;
		this.perSecond = perSecond;
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(this).addPathPatterns("/v1/**", "/public/**", "/demo/**");
	}

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		String path = request.getServletPath(); // decoded, like the path that chooses the controller
		if (path.startsWith("/public/") || path.startsWith("/demo/")) {
			limitAddress(request);
			return true;
		}
		String header = request.getHeader(HttpHeaders.AUTHORIZATION);
		if (header == null || !header.startsWith(PREFIX)) {
			limitAddress(request);
			throw new ResponseStatusException(UNAUTHORIZED, "Missing API key");
		}
		limiter.requireLeft(request.getRemoteAddr(), perSecond); // someone is guessing keys: do not ask the database
		Client caller = clients.authenticate(header.substring(PREFIX.length())).orElseThrow(() -> {
			limitAddress(request);
			return new ResponseStatusException(UNAUTHORIZED, "Unknown API key");
		});
		limiter.take(caller.id().toString(), perSecond, (int) (perSecond * 4));
		request.setAttribute("caller", caller);
		request.setAttribute("apiKey", header.substring(PREFIX.length()));
		return true;
	}

	private void limitAddress(HttpServletRequest request) {
		limiter.take(request.getRemoteAddr(), perSecond, (int) (perSecond * 4));
	}
}
