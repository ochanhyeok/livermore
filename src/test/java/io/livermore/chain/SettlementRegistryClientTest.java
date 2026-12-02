package io.livermore.chain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.web3j.utils.Numeric;

class SettlementRegistryClientTest {

    @Test
    void evmTxHash_isStoredAsIs() {
        String tx = "0x" + "ab".repeat(32);
        assertThat(Numeric.toHexString(SettlementRegistryClient.toBytes32(tx))).isEqualTo(tx);
    }

    @Test
    void missingTxHash_isZero_andOtherFormatsAreHashed() {
        assertThat(SettlementRegistryClient.toBytes32(null)).isEqualTo(new byte[32]);
        assertThat(SettlementRegistryClient.toBytes32("")).isEqualTo(new byte[32]);
        assertThat(SettlementRegistryClient.toBytes32("5Kd3...solana-style")).hasSize(32).isNotEqualTo(new byte[32]);
    }
}
