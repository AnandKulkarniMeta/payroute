package com.payroute.psp;

import java.net.URI;
import java.time.Duration;

public interface PspConnectionProperties {
    URI getBaseUrl();

    Duration getConnectTimeout();

    Duration getReadTimeout();
}
