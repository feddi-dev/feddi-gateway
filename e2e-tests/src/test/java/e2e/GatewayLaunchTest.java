package e2e;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayLaunchTest {
    @Test
    void missingVectorModuleReportsRequiredFlagBeforeLoadingConfiguration(@TempDir Path dir) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path jar = Path.of("docker", "feddi-gateway", "app.jar").toAbsolutePath();
        Path log = dir.resolve("gateway.log");
        var builder = new ProcessBuilder(java.toString(), "-jar", jar.toString())
            .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        builder.environment().remove("_JAVA_OPTIONS");
        builder.environment().remove("JDK_JAVA_OPTIONS");
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Gateway did not exit");
            String output = Files.readString(log);
            assertNotEquals(0, process.exitValue(), output);
            assertTrue(output.contains("--add-modules=jdk.incubator.vector"), output);
        } finally {
            process.destroyForcibly();
        }
    }
}
