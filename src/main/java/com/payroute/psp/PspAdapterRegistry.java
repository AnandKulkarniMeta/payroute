package com.payroute.psp;

import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class PspAdapterRegistry {

    private final Map<String, PspAdapter> adapters;

    public PspAdapterRegistry(List<PspAdapter> registeredAdapters) {
        Map<String, PspAdapter> byCode = new HashMap<>();
        for (PspAdapter adapter : registeredAdapters) {
            PspAdapter previous = byCode.putIfAbsent(adapter.pspCode(), adapter);
            if (previous != null) {
                throw new IllegalStateException("Duplicate PSP adapter registration: " + adapter.pspCode());
            }
        }
        adapters = Map.copyOf(byCode);
    }

    public Optional<PspAdapter> find(String pspCode) {
        return Optional.ofNullable(adapters.get(pspCode));
    }
}
