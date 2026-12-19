package dev.eventstore.ledger.api;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.context.annotation.Configuration;

@Configuration
@OpenAPIDefinition(info = @Info(title = "Event Store ledger", version = "1",
		description = "Play money only. Amounts are whole minor units, such as paise, sent as strings."),
		security = @SecurityRequirement(name = "API key"))
@SecurityScheme(name = "API key", type = SecuritySchemeType.HTTP, scheme = "bearer")
class ApiDocs {
}
