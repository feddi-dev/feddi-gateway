package dev.feddi.oauth2;

import dev.feddi.federation.extension.SubgraphExchangeFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.security.oauth2.client.AuthorizedClientServiceReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.ClientCredentialsReactiveOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.InMemoryReactiveOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.endpoint.OAuth2ClientCredentialsGrantRequest;
import org.springframework.security.oauth2.client.endpoint.ReactiveOAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.util.Assert;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Optional client-credentials example. No incoming WebFlux security chain is required. */
@AutoConfiguration
@ConditionalOnProperty(name = "feddi.gateway.subgraph.oauth2.enabled", havingValue = "true")
@EnableConfigurationProperties(SubgraphOAuth2AutoConfiguration.Settings.class)
public class SubgraphOAuth2AutoConfiguration {
    @ConfigurationProperties("feddi.gateway.subgraph.oauth2")
    record Settings(Map<String, Client> clients) {
        Settings {
            Assert.notEmpty(clients, "Configure at least one subgraph OAuth2 client");
            clients = Map.copyOf(clients);
        }
    }

    record Client(URI endpoint, URI tokenUri, String clientId, String clientSecret, Set<String> scopes) {
        Client {
            requireHttps(endpoint);
            requireHttps(tokenUri);
            Assert.hasText(clientId, "Missing client ID");
            Assert.hasText(clientSecret, "Missing client secret");
        }

        private static void requireHttps(URI uri) {
            Assert.isTrue(uri != null && "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                && uri.getUserInfo() == null && uri.getFragment() == null, "Expected an HTTPS endpoint");
        }

        ClientRegistration registration(String name) {
            return ClientRegistration.withRegistrationId(name).clientId(clientId).clientSecret(clientSecret)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .tokenUri(tokenUri.toString()).scope(scopes == null ? Set.of() : scopes).build();
        }

        @Override
        public String toString() {
            return "Subgraph OAuth2 client [redacted]";
        }
    }

    @Bean
    @Order(-200)
    SubgraphExchangeFilter subgraphOAuth2(Settings settings,
            ObjectProvider<ReactiveOAuth2AccessTokenResponseClient<OAuth2ClientCredentialsGrantRequest>> tokenClients) {
        var registrations = new InMemoryReactiveClientRegistrationRepository(settings.clients().entrySet().stream()
            .map(entry -> entry.getValue().registration(entry.getKey())).toList());
        var manager = new AuthorizedClientServiceReactiveOAuth2AuthorizedClientManager(registrations,
            new InMemoryReactiveOAuth2AuthorizedClientService(registrations));
        var provider = new ClientCredentialsReactiveOAuth2AuthorizedClientProvider();
        tokenClients.ifAvailable(provider::setAccessTokenResponseClient);
        manager.setAuthorizedClientProvider(provider);
        return filter(settings, manager);
    }

    static SubgraphExchangeFilter filter(Settings settings, ReactiveOAuth2AuthorizedClientManager manager) {
        // One service principal per registration. Spring Security still owns token storage and expiry.
        var pending = new ConcurrentHashMap<String, Authorization>();
        return (request, chain) -> {
            var client = settings.clients().get(request.subgraphName());
            if (client == null) {
                return chain.exchange(request);
            }
            if (!client.endpoint().equals(request.uri())) {
                return Mono.error(new IllegalStateException("OAuth2 endpoint mismatch for " + request.subgraphName()));
            }
            return Mono.defer(() -> pending.computeIfAbsent(request.subgraphName(),
                name -> new Authorization(name, manager, pending)).result)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("No subgraph OAuth2 token")))
                .flatMap(authorized -> {
                    request.headers().setBearerAuth(authorized.getAccessToken().getTokenValue());
                    return chain.exchange(request);
                });
        };
    }

    /** A late cancellation must never remove a newer authorization for the same registration. */
    private static final class Authorization {
        private final Mono<OAuth2AuthorizedClient> result;

        Authorization(String name, ReactiveOAuth2AuthorizedClientManager manager,
                      Map<String, Authorization> pending) {
            var request = OAuth2AuthorizeRequest.withClientRegistrationId(name).principal("feddi-gateway").build();
            result = Mono.defer(() -> manager.authorize(request))
                .doOnTerminate(() -> pending.remove(name, this))
                .doOnCancel(() -> pending.remove(name, this))
                .share();
        }
    }
}
