package uk.co.getsotto.access.identity;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;

import com.nimbusds.jose.jwk.ECKey;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.client.endpoint.NimbusJwtClientAuthenticationParametersConverter;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenValidator;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "access.sotto.enabled", havingValue = "true")
@EnableConfigurationProperties(SottoRegistration.class)
class SottoLogin {
    @Bean
    ECKey deploymentKey(SottoRegistration registration) throws Exception {
        return registration.loadKey();
    }

    @Bean
    HttpClient sottoHttpClient(SottoRegistration registration) {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5));
        // JSSE omits SNI for single-label hosts such as localhost. Caddy selects its certificate by name.
        String host = registration.issuer().getHost();
        if (!host.contains(":") && !host.matches("[0-9.]+")) {
            var tls = new SSLParameters();
            tls.setServerNames(List.of(new SNIHostName(host)));
            builder.sslParameters(tls);
        }
        return builder.build();
    }

    @Bean
    JdkClientHttpRequestFactory sottoRequests(HttpClient sottoHttpClient) {
        var factory = new JdkClientHttpRequestFactory(sottoHttpClient);
        factory.setReadTimeout(Duration.ofSeconds(10));
        return factory;
    }

    @Bean
    ClientRegistrationRepository registrations(SottoRegistration config) {
        String issuer = config.issuer().toString();
        return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId("sotto")
                .clientId(config.clientId()).clientAuthenticationMethod(ClientAuthenticationMethod.PRIVATE_KEY_JWT)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .issuerUri(issuer).authorizationUri(issuer + "/authorize").tokenUri(issuer + "/token")
                .jwkSetUri(issuer + "/jwks").redirectUri(config.callback().toString()).scope("openid")
                .clientSettings(ClientRegistration.ClientSettings.builder().requireProofKey(true).build()).build());
    }

    @Bean
    JwtDecoderFactory<ClientRegistration> idTokenDecoderFactory(JdkClientHttpRequestFactory requests) {
        var decoders = new ConcurrentHashMap<ClientRegistration, JwtDecoder>();
        return client -> decoders.computeIfAbsent(client, registration -> {
            var decoder = NimbusJwtDecoder.withJwkSetUri(registration.getProviderDetails().getJwkSetUri())
                    .restOperations(new RestTemplate(requests)).jwsAlgorithm(SignatureAlgorithm.ES256).build();
            decoder.setJwtValidator(JwtValidators.createDefaultWithValidators(new OidcIdTokenValidator(registration)));
            decoder.setClaimSetConverter(OidcIdTokenDecoderFactory.createDefaultClaimTypeConverter());
            return decoder;
        });
    }

    @Bean
    SecurityFilterChain registered(HttpSecurity http, SottoRegistration config, ECKey deploymentKey,
            JdkClientHttpRequestFactory requests) {
        var assertions = new NimbusJwtClientAuthenticationParametersConverter<OAuth2AuthorizationCodeGrantRequest>(
                registration -> deploymentKey);
        assertions.setJwtClientAssertionCustomizer(context -> context.getClaims().audience(List.of(config.issuer().toString())));
        var exchange = new RestClientAuthorizationCodeTokenResponseClient();
        exchange.setRestClient(RestClient.builder().requestFactory(requests)
                .configureMessageConverters(converters -> {
                    converters.addCustomConverter(new FormHttpMessageConverter());
                    converters.addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter());
                }).defaultStatusHandler(new OAuth2ErrorResponseErrorHandler()).build());
        exchange.addParametersConverter(assertions);
        var tokens = new HttpSessionOAuth2AuthorizedClientRepository();
        var sessions = new HttpSessionSecurityContextRepository();
        http.authorizeHttpRequests(routes -> routes
                .requestMatchers("/access/setup", "/access/setup/retry", "/access/setup/results/{id}",
                        "/js/access-setup.js", "/js/request-link.js", "/js/request-history-time.js",
                        "/js/request-reason.js").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET, "/orgs/{org}/connection", "/orgs/{org}/reviewer-groups", "/orgs/{org}/grant-reviews",
                        "/orgs/{org}/grant-reviews/{campaign}", "/orgs/{org}/grant-reviews/{campaign}/authorise",
                        "/orgs/{org}/grant-reviews/{campaign}/export",
                        "/orgs/{org}/environments", "/orgs/{org}/environments/{env}", "/orgs/{org}/environments/{env}/unpublish",
                        "/orgs/{org}/environments/{env}/edit-label", "/orgs/{org}/environments/{env}/review-policy", "/orgs/{org}/reviews", "/orgs/{org}/reviews/next",
                        "/orgs/{org}/reviews/awaiting-grant", "/orgs/{org}/reviews/renewals",
                        "/orgs/{org}/environments/{env}/renewals", "/renewals/{id}", "/orgs/{org}/my-requests",
                        "/orgs/{org}/my-requests/completed", "/orgs/{org}/dashboard", "/orgs/{org}/notifications", "/requests/{id}").authenticated()
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/orgs/{org}/environments", "/orgs/{org}/reviewer-groups", "/orgs/{org}/grant-reviews",
                        "/orgs/{org}/grant-reviews/{campaign}/inventory", "/orgs/{org}/grant-reviews/{campaign}/assignments",
                        "/orgs/{org}/grant-reviews/{campaign}/decisions", "/orgs/{org}/grant-reviews/{campaign}/complete",
                        "/orgs/{org}/grant-reviews/{campaign}/confirm-removal", "/orgs/{org}/grant-reviews/{campaign}/restart",
                        "/orgs/{org}/environments/{env}/requests", "/orgs/{org}/environments/{env}/unpublish",
                        "/orgs/{org}/environments/{env}/edit-label", "/orgs/{org}/environments/{env}/review-policy", "/orgs/{org}/notifications", "/requests/{id}/actions",
                        "/orgs/{org}/environments/{env}/renewals", "/renewals/{id}/actions").authenticated());
        return BrowserSecurity.publicShell(http)
                .securityContext(context -> context.securityContextRepository(sessions))
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, failure) ->
                        LoginBoundary.startSignIn(request, response)))
                .addFilterBefore(new LoginBoundary(config), OAuth2AuthorizationRequestRedirectFilter.class)
                .oauth2Login(login -> login.loginPage("/").authorizedClientRepository(tokens)
                        .authorizationEndpoint(endpoint -> endpoint.authorizationRequestRepository(new LoginAttempts()))
                        .tokenEndpoint(token -> token.accessTokenResponseClient(exchange))
                        .successHandler((request, response, auth) -> {
                            var identity = SottoIdentity.from((OidcUser) auth.getPrincipal());
                            tokens.removeAuthorizedClient("sotto", auth, request, response);
                            var context = SecurityContextHolder.createEmptyContext();
                            context.setAuthentication(new PreAuthenticatedAuthenticationToken(identity, null, List.of()));
                            SecurityContextHolder.setContext(context);
                            sessions.saveContext(context, request, response);
                            String path = (String) request.getAttribute(LoginBoundary.RETURN_PATH);
                            response.sendRedirect(LoginBoundary.allowed(path) ? path : "/");
                        })
                        .failureHandler((request, response, failure) -> response.sendError(401)))
                .logout(logout -> logout.logoutSuccessUrl("/"))
                .build();
    }
}
