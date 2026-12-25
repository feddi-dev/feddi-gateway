package dev.feddi.oauth2;

import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2ClientCredentialsGrantRequest;
import org.springframework.security.oauth2.client.endpoint.ReactiveOAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubgraphOAuth2Test {
    private static final String PREFIX = "feddi.gateway.subgraph.oauth2.";
    private static final String PRODUCTS = PREFIX + "clients.products.";
    private static final String ENDPOINT = "https://products.test/graphql";
    private static final SubgraphResponse OK = new SubgraphResponse(200, HttpHeaders.EMPTY, new byte[0]);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(SubgraphOAuth2AutoConfiguration.class));
    private final ApplicationContextRunner configured = runner.withPropertyValues(PREFIX + "enabled=true",
        PRODUCTS + "endpoint=" + ENDPOINT, PRODUCTS + "token-uri=https://auth.test/token",
        PRODUCTS + "client-id=gateway", PRODUCTS + "client-secret=example-secret", PRODUCTS + "scopes=read");

    @Configuration(proxyBeanMethods = false)
    static class Tokens {
        final AtomicInteger calls = new AtomicInteger();

        @Bean
        ReactiveOAuth2AccessTokenResponseClient<OAuth2ClientCredentialsGrantRequest> tokenClient() {
            return grant -> {
                assertThat(grant.getClientRegistration().getScopes()).containsExactly("read");
                calls.incrementAndGet();
                return Mono.just(OAuth2AccessTokenResponse.withToken("service")
                    .tokenType(OAuth2AccessToken.TokenType.BEARER).expiresIn(3600).build());
            };
        }
    }

    private static SubgraphRequest request(String name, String uri, SubgraphRequest.Kind kind) {
        var headers = new HttpHeaders();
        headers.setBearerAuth("user");
        return new SubgraphRequest(name, URI.create(uri), kind, FeddiGatewayRequestContext.empty(), headers, new byte[0]);
    }

    @Test
    void optInOnly() {
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(SubgraphExchangeFilter.class));
        configured.run(ctx -> assertThat(ctx).hasSingleBean(SubgraphExchangeFilter.class));
    }

    @Test
    void rejectsInsecureConfiguration() {
        for (String field : new String[]{"endpoint", "token-uri"}) {
            configured.withPropertyValues(PRODUCTS + field + "=http://insecure.test")
                .run(ctx -> assertThat(ctx).hasFailed());
        }
    }

    @Test
    void serviceTokenReplacesUserCredentialsAndIsReusedForBatchAndProbe() {
        configured.withUserConfiguration(Tokens.class).run(ctx -> {
            var filter = ctx.getBean(SubgraphExchangeFilter.class);
            for (var kind : SubgraphRequest.Kind.values()) {
                assertThat(filter.filter(request("products", ENDPOINT, kind), r -> {
                    assertThat(r.headers().get("authorization")).containsExactly("Bearer service");
                    return Mono.just(OK);
                }).block()).isSameAs(OK);
            }
            assertThat(ctx.getBean(Tokens.class).calls).hasValue(1);
            assertThat(ctx.getBean(SubgraphOAuth2AutoConfiguration.Settings.class).toString())
                .doesNotContain("example-secret");
        });
    }

    @Test
    void neverSendsCredentialsToChangedRouteAndLeavesUnmappedRequestsAlone() {
        configured.withUserConfiguration(Tokens.class).run(ctx -> {
            var filter = ctx.getBean(SubgraphExchangeFilter.class);
            var changed = request("products", ENDPOINT + "/other", SubgraphRequest.Kind.SINGLE);
            assertThatThrownBy(() -> filter.filter(changed, r -> Mono.just(OK)).block())
                .hasMessageContaining("endpoint mismatch");
            var other = request("inventory", ENDPOINT, SubgraphRequest.Kind.SINGLE);
            assertThat(filter.filter(other, r -> Mono.just(OK)).block()).isSameAs(OK);
            assertThat(other.headers().getFirst("authorization")).isEqualTo("Bearer user");
            assertThat(ctx.getBean(Tokens.class).calls).hasValue(0);
        });
    }

    @Test
    void cancellationAndFailureAllowNewAuthorizationAttempts() {
        configured.run(ctx -> {
            var settings = ctx.getBean(SubgraphOAuth2AutoConfiguration.Settings.class);
            var attempts = new AtomicInteger();
            var cancellations = new AtomicInteger();
            var filter = SubgraphOAuth2AutoConfiguration.filter(settings, r -> {
                if (attempts.incrementAndGet() == 1) {
                    return Mono.<OAuth2AuthorizedClient>never()
                        .doOnCancel(cancellations::incrementAndGet);
                }
                return Mono.error(new IllegalStateException("denied"));
            });
            var call = filter.filter(request("products", ENDPOINT, SubgraphRequest.Kind.SINGLE), r -> Mono.just(OK));
            var first = call.subscribe();
            var second = call.subscribe();
            first.dispose();
            assertThat(cancellations).hasValue(0);
            second.dispose();
            assertThat(cancellations).hasValue(1);
            assertThatThrownBy(call::block).hasMessage("denied");
            assertThatThrownBy(call::block).hasMessage("denied");
            assertThat(attempts).hasValue(3);
        });
    }

    @Test
    void noFallbackToUserCredentialsOnAuthorizationFailure() {
        configured.run(ctx -> {
            var settings = ctx.getBean(SubgraphOAuth2AutoConfiguration.Settings.class);
            var request = request("products", ENDPOINT, SubgraphRequest.Kind.SINGLE);
            var empty = SubgraphOAuth2AutoConfiguration.filter(settings, r -> Mono.empty());
            var failed = SubgraphOAuth2AutoConfiguration.filter(settings, r -> Mono.error(new IllegalStateException("denied")));
            assertThatThrownBy(() -> empty.filter(request, r -> Mono.just(OK)).block()).hasMessageContaining("No subgraph");
            assertThatThrownBy(() -> failed.filter(request, r -> Mono.just(OK)).block()).hasMessage("denied");
        });
    }
}
