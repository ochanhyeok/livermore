package io.livermore.config;

import java.math.BigDecimal;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("livermore")
public record LivermoreProperties(
        String merchantName,
        Hsp hsp,
        Payer payer,
        Receiver receiver,
        Chain chain,
        Chaos chaos,
        Scheduler scheduler) {

    public record Hsp(
            String mode,
            String mcpUrl,
            Duration requestTimeout,
            Duration pollInterval,
            Duration pendingAfter,
            String preferredCoin,
            String preferredTokenAddress,
            Duration mockQuoteTtl,
            Duration mockSubmitLatency) {
        public boolean isMock() {
            return !"mcp".equalsIgnoreCase(mode);
        }
    }

    public record Payer(
            String privateKey,
            BigDecimal maxPerPaymentUsd,
            BigDecimal maxGasUsd,
            boolean autoApprove,
            String balanceRpcUrl) {}

    public record Receiver(String payTo, String baseUrl, BigDecimal basePriceUsd) {}

    public record Chain(boolean enabled, String rpcUrl, long chainId, String registryAddress, String explorerUrl) {}

    public record Chaos(boolean enabled, boolean halt) {}

    public record Scheduler(Duration tick) {}
}
