package com.payroute;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class FlywayProfileConfigTest {

    @Test
    void prodAndTestProfilesExcludeDevSeedLocation() {
        Properties base = loadYaml("application.yml");
        Properties prod = loadYaml("application-prod.yml");
        Properties test = loadYaml("application-test.yml");
        Properties dev = loadYaml("application-dev.yml");

        assertThat(base.getProperty("spring.flyway.locations")).isEqualTo("classpath:db/migration");
        assertThat(prod.getProperty("spring.flyway.locations"))
                .isEqualTo("classpath:db/migration")
                .doesNotContain("db/dev");
        assertThat(test.getProperty("spring.flyway.locations"))
                .isEqualTo("classpath:db/migration")
                .doesNotContain("db/dev");
        assertThat(dev.getProperty("spring.flyway.locations"))
                .contains("classpath:db/migration")
                .contains("classpath:db/dev");
        assertThat(base.getProperty("spring.flyway.out-of-order")).isNull();
        assertThat(prod.getProperty("spring.flyway.out-of-order")).isNull();
        assertThat(test.getProperty("spring.flyway.out-of-order")).isNull();
        assertThat(dev.getProperty("spring.flyway.out-of-order")).isEqualTo("true");
    }

    private Properties loadYaml(String resourcePath) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(resourcePath));
        Properties props = yaml.getObject();
        assertThat(props).isNotNull();
        return props;
    }
}
