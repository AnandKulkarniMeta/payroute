package com.payroute.intent;

import com.payroute.psp.ConfirmDeadlineProperties;
import com.payroute.psp.PspSimpsp2Properties;
import com.payroute.psp.PspSimpspProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResolverConfigurationValidatorTest {

    @Test
    void minimumAgeMustExceedBothProviderReadTimeouts() {
        ResolverProperties resolver = new ResolverProperties();
        resolver.setMinAge(Duration.ofSeconds(2));
        PspSimpspProperties simpsp = new PspSimpspProperties();
        simpsp.setReadTimeout(Duration.ofSeconds(1));
        PspSimpsp2Properties simpsp2 = new PspSimpsp2Properties();
        simpsp2.setReadTimeout(Duration.ofSeconds(1));
        ConfirmDeadlineProperties confirmDeadline = new ConfirmDeadlineProperties();
        ResolverConfigurationValidator validator =
                new ResolverConfigurationValidator(resolver, simpsp, simpsp2, confirmDeadline);

        assertThatThrownBy(validator::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must exceed the confirm deadline");

        resolver.setMinAge(Duration.ofSeconds(6));
        assertThatCode(validator::validate).doesNotThrowAnyException();

        simpsp2.setReadTimeout(Duration.ofSeconds(7));
        assertThatThrownBy(validator::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("every PSP read timeout");
    }
}
