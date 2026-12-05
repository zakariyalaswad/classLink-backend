package xakariya.classlink.config;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Value("${app.cors.allowed-origins}")
    private List<String> allowedOrigins;

    /** When true, every API call (except profile bootstrap) requires a Firebase token with email_verified=true. */
    @Value("${app.auth.require-email-verified:true}")
    private boolean requireEmailVerified;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/error").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/forgot-password").permitAll()
                        // Profile bootstrap is allowed before the email is verified (sign-up flow).
                        .requestMatchers(HttpMethod.POST, "/api/auth/register").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/auth/resend-welcome").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/auth/me").authenticated()
                        .requestMatchers("/api/**").access(emailVerifiedAuthorization())
                        .anyRequest().denyAll())
                .exceptionHandling(ex -> ex.accessDeniedHandler((request, response, denied) -> {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType("application/json;charset=UTF-8");
                    var current = SecurityContextHolder.getContext().getAuthentication();
                    if (requireEmailVerified && !isEmailVerified(current)) {
                        response.getWriter().write(
                                "{\"error\":\"Veuillez vérifier votre adresse email avant d'accéder à ClassLink.\",\"code\":\"EMAIL_NOT_VERIFIED\"}");
                    } else {
                        response.getWriter().write("{\"error\":\"Accès refusé\"}");
                    }
                }))
                .oauth2ResourceServer(oauth -> oauth.jwt(Customizer.withDefaults()))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable);
        return http.build();
    }

    private AuthorizationManager<RequestAuthorizationContext> emailVerifiedAuthorization() {
        return (authentication, context) -> {
            Authentication a = authentication.get();
            boolean authenticated = a != null && a.isAuthenticated() && !(a instanceof AnonymousAuthenticationToken);
            if (!authenticated) {
                return new AuthorizationDecision(false);
            }
            return new AuthorizationDecision(!requireEmailVerified || isEmailVerified(a));
        };
    }

    /** Firebase ID tokens carry the boolean claim "email_verified". */
    static boolean isEmailVerified(Authentication a) {
        if (a instanceof JwtAuthenticationToken token) {
            Object claim = token.getToken().getClaims().get("email_verified");
            return Boolean.TRUE.equals(claim) || "true".equalsIgnoreCase(String.valueOf(claim));
        }
        return false;
    }

    /** Validates Firebase Auth ID tokens (signature, issuer and audience = Firebase project). */
    @Bean
    @Profile("!test")
    public JwtDecoder jwtDecoder(@Value("${firebase.project-id}") String projectId) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(
                "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com").build();
        OAuth2TokenValidator<Jwt> audience = jwt -> jwt.getAudience().contains(projectId)
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Wrong audience", null));
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer("https://securetoken.google.com/" + projectId), audience));
        return decoder;
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(allowedOrigins);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(false);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }
}
