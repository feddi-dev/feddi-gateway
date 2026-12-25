package dev.feddi.oauth2;

import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphResponse;
import io.netty.handler.ssl.SslContextBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveClientCredentialsTokenResponseClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;

import javax.net.ssl.KeyManagerFactory;
import java.net.URI;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OAuth2RenewalTest {
    private static final String CLIENT = "feddi.gateway.subgraph.oauth2.clients.products.";

    @Test
    void concurrentRequestsShareOneRenewalOverHttps(@TempDir Path directory) throws Exception {
        var store = directory.resolve("server.p12");
        var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", "server", "-keyalg", "EC", "-dname", "CN=localhost",
            "-ext", "SAN=ip:127.0.0.1", "-storetype", "PKCS12", "-keystore", store.toString(),
            "-storepass", "changeit", "-validity", "2").inheritIO().start();
        assertThat(keytool.waitFor()).isZero();
        var keys = KeyStore.getInstance(store.toFile(), "changeit".toCharArray());
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, "changeit".toCharArray());
        var serverSsl = SslContextBuilder.forServer(managers).build();
        var clientSsl = SslContextBuilder.forClient().trustManager((X509Certificate) keys.getCertificate("server")).build();
        var http = HttpClient.create().secure(spec -> spec.sslContext(clientSsl));
        var tokens = new WebClientReactiveClientCredentialsTokenResponseClient();
        tokens.setWebClient(WebClient.builder().clientConnector(new ReactorClientHttpConnector(http)).build());
        var grants = new AtomicInteger();
        var server = HttpServer.create().host("127.0.0.1").port(0).secure(spec -> spec.sslContext(serverSsl))
            .route(routes -> routes.post("/token", (request, response) -> {
                int grant = grants.incrementAndGet();
                // The first grant falls inside Spring Security's renewal skew immediately.
                String json = """
                    {"access_token":"token-%d","token_type":"Bearer","expires_in":%d}
                    """.formatted(grant, grant == 1 ? 1 : 3600);
                return response.header("Content-Type", "application/json")
                    .sendString(request.receive().aggregate().asString().map(form -> {
                        assertThat(form).contains("grant_type=client_credentials");
                        return json;
                    }));
            })).bindNow();
        try {
            String url = "https://127.0.0.1:" + server.port();
            new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(SubgraphOAuth2AutoConfiguration.class))
                .withBean(WebClientReactiveClientCredentialsTokenResponseClient.class, () -> tokens)
                .withPropertyValues("feddi.gateway.subgraph.oauth2.enabled=true", CLIENT + "endpoint=" + url,
                    CLIENT + "token-uri=" + url + "/token", CLIENT + "client-id=test", CLIENT + "client-secret=test")
                .run(ctx -> {
                    var filter = ctx.getBean(SubgraphExchangeFilter.class);
                    assertThat(call(filter, url).block(Duration.ofSeconds(15))).isEqualTo("Bearer token-1");
                    var burst = Flux.range(0, 50).flatMap(i -> call(filter, url)).collectList().block(Duration.ofSeconds(15));
                    assertThat(burst).hasSize(50).containsOnly("Bearer token-2");
                    assertThat(call(filter, url).block(Duration.ofSeconds(5))).isEqualTo("Bearer token-2");
                    assertThat(grants).hasValue(2);
                });
        } finally {
            server.disposeNow();
        }
    }

    private Mono<String> call(SubgraphExchangeFilter filter, String url) {
        var request = new SubgraphRequest("products", URI.create(url), SubgraphRequest.Kind.SINGLE,
            FeddiGatewayRequestContext.empty(), new HttpHeaders(), new byte[0]);
        return filter.filter(request, r -> Mono.just(new SubgraphResponse(200, r.headers(), new byte[0])))
            .map(response -> response.headers().getFirst(HttpHeaders.AUTHORIZATION));
    }
}
