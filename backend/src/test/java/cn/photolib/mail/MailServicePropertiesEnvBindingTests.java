package cn.photolib.mail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证生产 {@code src/main/resources/application.yml} 通过 {@code spring.config.import}
 * 读取 {@code .env}（含引号、{@code Bearer } 前缀、{@code /#/}、{@code /api/v1}）时，
 * 能够正确绑定到 {@link MailServiceProperties}。
 */
class MailServicePropertiesEnvBindingTests {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(MailServiceProperties.class)
    static class PropertiesOnlyConfig {
    }

    @Test
    void bindsQuotedEnvFileThroughMainApplicationYaml(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(envFile, """
                MAIL_SERVICE_URL="http://127.0.0.1:8092/#/clients"
                MAIL_SERVICE_PUBLIC_URL='https://mail.example.test/#/'
                MAIL_SERVICE_TOKEN="Bearer pm_test_key_from_dotenv"
                """);

        Path mainYaml = Path.of("src/main/resources/application.yml").toAbsolutePath();
        assertThat(mainYaml).isRegularFile();

        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(PropertiesOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.config.location=file:" + mainYaml,
                        "spring.config.import=optional:file:" + envFile.toAbsolutePath() + "[.properties]",
                        "spring.main.banner-mode=off"
                )
                .run()) {
            MailServiceProperties props = ctx.getBean(MailServiceProperties.class);
            assertThat(props.enabled()).isTrue();
            assertThat(props.normalizedBaseUrl()).isEqualTo("http://127.0.0.1:8092");
            assertThat(props.normalizedPublicUrl()).isEqualTo("https://mail.example.test");
            assertThat(props.normalizedToken()).isEqualTo("pm_test_key_from_dotenv");
        }
    }

    @Test
    void bindsBarePublicUrlFallbackThroughMainApplicationYaml(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(envFile, """
                MAIL_SERVICE_URL=
                MAIL_SERVICE_PUBLIC_URL=mail.example.test/api/v1/
                MAIL_SERVICE_TOKEN=pm_bare_token
                """);

        Path mainYaml = Path.of("src/main/resources/application.yml").toAbsolutePath();
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(PropertiesOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.config.location=file:" + mainYaml,
                        "spring.config.import=optional:file:" + envFile.toAbsolutePath() + "[.properties]",
                        "spring.main.banner-mode=off"
                )
                .run()) {
            MailServiceProperties props = ctx.getBean(MailServiceProperties.class);
            assertThat(props.enabled()).isTrue();
            assertThat(props.normalizedBaseUrl()).isEqualTo("https://mail.example.test");
            assertThat(props.normalizedPublicUrl()).isEqualTo("https://mail.example.test");
            assertThat(props.normalizedToken()).isEqualTo("pm_bare_token");
        }
    }
}
