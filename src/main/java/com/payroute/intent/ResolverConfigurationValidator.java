package com.payroute.intent;

import com.payroute.psp.ConfirmDeadlineProperties;
import com.payroute.psp.PspSimpsp2Properties;
import com.payroute.psp.PspSimpspProperties;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

@Component
public class ResolverConfigurationValidator {

    private final ResolverProperties resolver;
    private final PspSimpspProperties simpsp;
    private final PspSimpsp2Properties simpsp2;
    private final ConfirmDeadlineProperties confirmDeadline;

    public ResolverConfigurationValidator(
            ResolverProperties resolver,
            PspSimpspProperties simpsp,
            PspSimpsp2Properties simpsp2,
            ConfirmDeadlineProperties confirmDeadline
    ) {
        this.resolver = resolver;
        this.simpsp = simpsp;
        this.simpsp2 = simpsp2;
        this.confirmDeadline = confirmDeadline;
    }

    @PostConstruct
    public void validate() {
        resolver.validate();
        if (resolver.getMinAge().compareTo(confirmDeadline.getDeadline()) <= 0
                || resolver.getMinAge().compareTo(simpsp.getReadTimeout()) <= 0
                || resolver.getMinAge().compareTo(simpsp2.getReadTimeout()) <= 0) {
            throw new IllegalStateException(
                    "payroute.resolver.min-age must exceed the confirm deadline and every PSP read timeout"
            );
        }
    }
}
