package dev.feddi.federation.app;

/** Exercise the same live WebFlux filter and header customizer contract over direct HTTP. */
class DirectHeaderForwardingIntegrationTest extends HeaderForwardingIntegrationTest {
    @Override
    String transport() {
        return "direct";
    }
}
