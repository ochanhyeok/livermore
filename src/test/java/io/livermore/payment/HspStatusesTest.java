package io.livermore.payment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class HspStatusesTest {

    @ParameterizedTest
    @CsvSource({
            "payment-submitted, SUBMITTED",
            "payment-verified, SUBMITTED",
            "payment-processing, SUBMITTED",
            "payment-included, SUBMITTED",
            "payment-timeout, SUBMITTED",   // recoverable: keep querying, never re-order
            "payment-safe, SAFE",           // half confirmations, not final
            "payment-finalized, FINALIZED",
            "payment-failed, FAILED"
    })
    void mapsEveryDocumentedStatus(String hsp, PaymentStatus expected) {
        assertThat(HspStatuses.map(hsp)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"payment-weird", "''"})
    void unknownStatus_isNotGuessed(String hsp) {
        assertThat(HspStatuses.map(hsp)).isNull();
    }
}
