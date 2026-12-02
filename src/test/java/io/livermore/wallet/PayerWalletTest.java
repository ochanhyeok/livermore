package io.livermore.wallet;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.livermore.config.Json;
import org.junit.jupiter.api.Test;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;
import org.web3j.crypto.StructuredDataEncoder;
import org.web3j.utils.Numeric;

class PayerWalletTest {

    // Well-known throwaway test key (Hardhat account #0). Never holds real funds.
    static final String TEST_KEY = "0xac0974bec39a17e36ba4a6b4d238ff944bacb478cbed5efcae784d7bf4f2ff80";
    static final String TEST_ADDR = "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266";

    static final String TYPED = """
            {
              "types": {
                "EIP712Domain": [
                  {"name":"name","type":"string"},{"name":"version","type":"string"},
                  {"name":"chainId","type":"uint256"},{"name":"verifyingContract","type":"address"}],
                "TransferWithAuthorization": [
                  {"name":"from","type":"address"},{"name":"to","type":"address"},
                  {"name":"value","type":"uint256"},{"name":"validAfter","type":"uint256"},
                  {"name":"validBefore","type":"uint256"},{"name":"nonce","type":"bytes32"}]
              },
              "primaryType": "TransferWithAuthorization",
              "domain": {"name":"USDC","version":"2","chainId":11155111,
                         "verifyingContract":"0x1c7D4B196Cb0C7B01d743Fbc6116a902379C7238"},
              "message": {"from":"0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266",
                          "to":"0x1111111111111111111111111111111111111111",
                          "value":"100000","validAfter":"0","validBefore":"1796220000",
                          "nonce":"0x0000000000000000000000000000000000000000000000000000000000000001"}
            }
            """;

    @Test
    void signature_is65Bytes_andRecoversToPayer() {
        PayerWallet wallet = TestWallets.withKey(TEST_KEY);
        assertThat(wallet.address()).isEqualTo(TEST_ADDR);

        String sig = wallet.signTypedData(Json.parse(TYPED));

        assertThat(Numeric.hexStringToByteArray(sig)).hasSize(65);
        assertThat(PayerWallet.recover(Json.parse(TYPED), sig)).isEqualTo(TEST_ADDR);
    }

    @Test
    void signature_matchesIndependentWeb3jComputation() throws Exception {
        PayerWallet wallet = TestWallets.withKey(TEST_KEY);
        byte[] hash = new StructuredDataEncoder(TYPED).hashStructuredData();
        Sign.SignatureData expected = Sign.signMessage(hash, Credentials.create(TEST_KEY).getEcKeyPair(), false);

        String sig = wallet.signTypedData(Json.parse(TYPED));

        byte[] b = Numeric.hexStringToByteArray(sig);
        assertThat(java.util.Arrays.copyOfRange(b, 0, 32)).isEqualTo(expected.getR());
        assertThat(java.util.Arrays.copyOfRange(b, 32, 64)).isEqualTo(expected.getS());
        assertThat(b[64]).isIn((byte) 27, (byte) 28);
    }

    @Test
    void missingEip712DomainType_isDerived_withoutChangingTheHash() {
        JsonNode full = Json.parse(TYPED);
        com.fasterxml.jackson.databind.node.ObjectNode stripped = full.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) stripped.get("types")).remove("EIP712Domain");

        assertThat(PayerWallet.hash(stripped)).isEqualTo(PayerWallet.hash(full));
    }

    @Test
    void signing_doesNotMutateTheServerProvidedObject() {
        JsonNode original = Json.parse(TYPED);
        com.fasterxml.jackson.databind.node.ObjectNode noDomain = original.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) noDomain.get("types")).remove("EIP712Domain");
        String before = noDomain.toString();

        TestWallets.withKey(TEST_KEY).signTypedData(noDomain);

        assertThat(noDomain.toString()).isEqualTo(before);
    }

    @Test
    void ephemeralWallet_isUsedInMockModeWithoutKey() {
        PayerWallet wallet = TestWallets.withKey("");
        assertThat(wallet.ephemeral()).isTrue();
        assertThat(Keys.toChecksumAddress(wallet.address())).startsWith("0x");
    }
}
