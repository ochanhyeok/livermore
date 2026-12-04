package io.livermore.wallet;

import io.livermore.config.LivermoreProperties;
import java.math.BigDecimal;
import java.time.Duration;

final class TestWallets {

    private TestWallets() {}

    static PayerWallet withKey(String key) {
        LivermoreProperties props = new LivermoreProperties(
                "Livermore",
                new LivermoreProperties.Hsp("mock", "", Duration.ofSeconds(5), Duration.ofSeconds(15),
                        Duration.ofMinutes(10), "USDC", null, Duration.ofMinutes(5), Duration.ZERO),
                new LivermoreProperties.Payer(key, BigDecimal.ONE, BigDecimal.ZERO, false, ""),
                null, null, null, null);
        return new PayerWallet(props);
    }
}
