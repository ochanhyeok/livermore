package io.livermore.wallet;

import io.livermore.config.LivermoreProperties;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.http.HttpService;

/**
 * HSP guide: check the payer's balance of the exact token contract before signing.
 * Needs an RPC URL for the payment network; without one the check is skipped (and reported).
 */
@Component
public class BalanceChecker {

    private final Web3j web3j;

    public BalanceChecker(LivermoreProperties props) {
        String url = props.payer().balanceRpcUrl();
        this.web3j = url == null || url.isBlank() ? null : Web3j.build(new HttpService(url));
    }

    public boolean enabled() {
        return web3j != null;
    }

    public Optional<BigInteger> balanceOf(String token, String owner) {
        if (web3j == null) {
            return Optional.empty();
        }
        Function fn = new Function("balanceOf", List.of(new Address(owner)), List.of(new TypeReference<Uint256>() {}));
        try {
            String result = web3j.ethCall(
                    Transaction.createEthCallTransaction(owner, token, FunctionEncoder.encode(fn)),
                    DefaultBlockParameterName.LATEST).send().getValue();
            @SuppressWarnings("rawtypes")
            List<Type> decoded = FunctionReturnDecoder.decode(result, fn.getOutputParameters());
            return Optional.of((BigInteger) decoded.get(0).getValue());
        } catch (Exception e) {
            throw new IllegalStateException("balanceOf call failed: " + e.getMessage(), e);
        }
    }
}
