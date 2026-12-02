package io.livermore.wallet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.livermore.config.Json;
import io.livermore.config.LivermoreProperties;
import java.math.BigInteger;
import java.security.SignatureException;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;
import org.web3j.crypto.StructuredDataEncoder;
import org.web3j.utils.Numeric;

/**
 * Payer key holder. Signs the eip712 object returned by prepare_payment as-is
 * (domain, types, primaryType and message are not modified). The key is never logged.
 */
@Component
public class PayerWallet {

    private static final Logger log = LoggerFactory.getLogger(PayerWallet.class);

    private final Credentials credentials;
    private final boolean ephemeral;

    public PayerWallet(LivermoreProperties props) {
        String key = props.payer().privateKey();
        if (key == null || key.isBlank()) {
            if (!props.hsp().isMock()) {
                throw new IllegalStateException("LIVERMORE_PRIVATE_KEY is required in mcp mode (put it in .env)");
            }
            try {
                this.credentials = Credentials.create(Keys.createEcKeyPair());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            this.ephemeral = true;
            log.warn("No LIVERMORE_PRIVATE_KEY set: using an ephemeral payer key for mock mode ({})", address());
        } else {
            this.credentials = Credentials.create(key.trim());
            this.ephemeral = false;
            log.info("Payer wallet loaded: {}", address());
        }
    }

    public String address() {
        return Keys.toChecksumAddress(credentials.getAddress());
    }

    public boolean ephemeral() {
        return ephemeral;
    }

    public Credentials credentials() {
        return credentials;
    }

    /** EIP-712 signature as 0x-prefixed 65 bytes (r || s || v, v = 27/28). */
    public String signTypedData(JsonNode eip712) {
        byte[] hash = hash(eip712);
        Sign.SignatureData sig = Sign.signMessage(hash, credentials.getEcKeyPair(), false);
        return toHex(sig);
    }

    public static String recover(JsonNode eip712, String signatureHex) {
        byte[] sig = Numeric.hexStringToByteArray(signatureHex);
        if (sig.length != 65) {
            throw new IllegalArgumentException("signature must be 65 bytes");
        }
        byte v = sig[64];
        if (v < 27) {
            v += 27;
        }
        Sign.SignatureData data = new Sign.SignatureData(v, Arrays.copyOfRange(sig, 0, 32), Arrays.copyOfRange(sig, 32, 64));
        try {
            BigInteger pub = Sign.signedMessageHashToKey(hash(eip712), data);
            return Keys.toChecksumAddress(Keys.getAddress(pub));
        } catch (SignatureException e) {
            throw new IllegalArgumentException("cannot recover signer", e);
        }
    }

    static byte[] hash(JsonNode eip712) {
        try {
            return new StructuredDataEncoder(Json.write(withDomainType(eip712))).hashStructuredData();
        } catch (Exception e) {
            throw new IllegalArgumentException("cannot hash eip712 typed data: " + e.getMessage(), e);
        }
    }

    /**
     * web3j needs EIP712Domain listed in types; some servers omit it because it is implied by the
     * domain fields. Adding it from the domain keys does not change the hash.
     */
    static JsonNode withDomainType(JsonNode eip712) {
        if (eip712.path("types").has("EIP712Domain")) {
            return eip712;
        }
        ObjectNode copy = eip712.deepCopy();
        JsonNode domain = copy.path("domain");
        ArrayNode fields = Json.M.createArrayNode();
        addIf(fields, domain, "name", "string");
        addIf(fields, domain, "version", "string");
        addIf(fields, domain, "chainId", "uint256");
        addIf(fields, domain, "verifyingContract", "address");
        addIf(fields, domain, "salt", "bytes32");
        ((ObjectNode) copy.path("types")).set("EIP712Domain", fields);
        return copy;
    }

    private static void addIf(ArrayNode fields, JsonNode domain, String name, String type) {
        if (domain.has(name)) {
            ObjectNode f = fields.addObject();
            f.put("name", name);
            f.put("type", type);
        }
    }

    private static String toHex(Sign.SignatureData sig) {
        byte[] out = new byte[65];
        System.arraycopy(sig.getR(), 0, out, 0, 32);
        System.arraycopy(sig.getS(), 0, out, 32, 32);
        out[64] = sig.getV()[0];
        return Numeric.toHexString(out);
    }
}
