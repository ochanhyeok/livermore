package io.livermore.chain;

import io.livermore.config.LivermoreProperties;
import io.livermore.wallet.PayerWallet;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Bytes32;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.http.HttpService;
import org.web3j.tx.RawTransactionManager;
import org.web3j.tx.response.PollingTransactionReceiptProcessor;
import org.web3j.utils.Numeric;

/** Calls LivermoreSettlementRegistry on HSK Chain (record / isRecorded). */
@Component
public class SettlementRegistryClient {

    private static final Logger log = LoggerFactory.getLogger(SettlementRegistryClient.class);
    private static final BigInteger GAS_LIMIT = BigInteger.valueOf(300_000);

    private final LivermoreProperties.Chain cfg;
    private final PayerWallet wallet;
    private final Web3j web3j;
    private final String status;

    public SettlementRegistryClient(LivermoreProperties props, PayerWallet wallet) {
        this.cfg = props.chain();
        this.wallet = wallet;
        if (!cfg.enabled()) {
            this.web3j = null;
            this.status = "disabled";
        } else if (cfg.registryAddress() == null || cfg.registryAddress().isBlank()) {
            this.web3j = null;
            this.status = "disabled: REGISTRY_ADDRESS is empty";
        } else {
            Web3j client = Web3j.build(new HttpService(cfg.rpcUrl()));
            String problem = operatorProblem(client);
            this.web3j = problem == null ? client : null;
            this.status = problem == null ? "enabled: " + cfg.registryAddress() : "disabled: " + problem;
        }
        if (cfg.enabled() && web3j == null) {
            log.warn("On-chain receipts {}", status);
        } else if (web3j != null) {
            log.info("On-chain receipts enabled: registry {} on chain {}, operator = payer {}", cfg.registryAddress(), cfg.chainId(), wallet.address());
        }
    }

    /**
     * record() is onlyOperator. If our key is not the registry's operator every record would revert
     * with NotOperator, so refuse up front instead of retrying forever.
     */
    private String operatorProblem(Web3j client) {
        Function fn = new Function("operator", List.of(), List.of(new TypeReference<Address>() {}));
        try {
            String out = client.ethCall(
                    Transaction.createEthCallTransaction(wallet.address(), cfg.registryAddress(), FunctionEncoder.encode(fn)),
                    DefaultBlockParameterName.LATEST).send().getValue();
            String operator = (String) FunctionReturnDecoder.decode(out, fn.getOutputParameters()).get(0).getValue();
            if (!operator.equalsIgnoreCase(wallet.address())) {
                return "payer " + wallet.address() + " is not the registry operator " + operator
                        + " (set LIVERMORE_PRIVATE_KEY to the deployer wallet)";
            }
            return null;
        } catch (Exception e) {
            return "cannot read operator() from " + cfg.registryAddress() + " via " + cfg.rpcUrl() + ": " + e.getMessage();
        }
    }

    public boolean enabled() {
        return web3j != null;
    }

    public String status() {
        return status;
    }

    public String explorerTx(String txHash) {
        return txHash == null ? null : cfg.explorerUrl() + "/tx/" + txHash;
    }

    public String registryAddress() {
        return cfg.registryAddress();
    }

    public boolean isRecorded(String paymentRequestId) {
        Function fn = new Function("isRecorded", List.of(new Utf8String(paymentRequestId)),
                List.of(new TypeReference<Bool>() {}));
        try {
            String out = web3j.ethCall(
                    Transaction.createEthCallTransaction(wallet.address(), cfg.registryAddress(), FunctionEncoder.encode(fn)),
                    DefaultBlockParameterName.LATEST).send().getValue();
            return (Boolean) FunctionReturnDecoder.decode(out, fn.getOutputParameters()).get(0).getValue();
        } catch (Exception e) {
            throw new IllegalStateException("isRecorded call failed: " + e.getMessage(), e);
        }
    }

    /** Sends record(...) and waits for the receipt. Returns the HSK Chain tx hash. */
    public String record(String paymentRequestId, String payer, String payTo, BigInteger amountRaw,
                         String hspTxSignature, String network) {
        Function fn = recordCall(paymentRequestId, payer, payTo, amountRaw, hspTxSignature, network);
        try {
            BigInteger gasPrice = web3j.ethGasPrice().send().getGasPrice();
            RawTransactionManager tm = new RawTransactionManager(web3j, wallet.credentials(), cfg.chainId());
            EthSendTransaction sent = tm.sendTransaction(gasPrice, GAS_LIMIT, cfg.registryAddress(), FunctionEncoder.encode(fn), BigInteger.ZERO);
            if (sent.hasError()) {
                throw new IllegalStateException("record tx rejected: " + sent.getError().getMessage());
            }
            String txHash = sent.getTransactionHash();
            log.info("Registry record tx sent: {}", txHash);
            TransactionReceipt receipt = new PollingTransactionReceiptProcessor(web3j, 2000, 60).waitForTransactionReceipt(txHash);
            if (!receipt.isStatusOK()) {
                throw new IllegalStateException("record tx reverted: " + txHash);
            }
            return txHash;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("record failed: " + e.getMessage(), e);
        }
    }

    /** Result of a dry-run (eth_call) of record(); costs no gas. */
    public record Simulation(boolean reverted, String error) {}

    /**
     * Dry-runs record(...) as the operator. Used to show that the contract itself refuses a second
     * receipt for the same payment (AlreadyRecorded), independent of our own isRecorded() check.
     */
    public Simulation simulateRecord(String paymentRequestId, String payer, String payTo, BigInteger amountRaw,
                                     String hspTxSignature, String network) {
        Function fn = recordCall(paymentRequestId, payer, payTo, amountRaw, hspTxSignature, network);
        try {
            var r = web3j.ethCall(Transaction.createEthCallTransaction(wallet.address(), cfg.registryAddress(),
                    FunctionEncoder.encode(fn)), DefaultBlockParameterName.LATEST).send();
            if (r.getError() == null && !r.isReverted()) {
                return new Simulation(false, null);
            }
            String data = r.getError() != null && r.getError().getData() != null ? r.getError().getData().replace("\"", "") : "";
            return new Simulation(true, customError(data));
        } catch (Exception e) {
            throw new IllegalStateException("simulation failed: " + e.getMessage(), e);
        }
    }

    private static String customError(String data) {
        for (String sig : new String[] {"AlreadyRecorded(bytes32)", "NotOperator()", "InvalidReceipt()"}) {
            if (data.startsWith(Hash.sha3String(sig).substring(0, 10))) {
                return sig.substring(0, sig.indexOf('(')) + (data.length() > 10 ? " 0x" + data.substring(10) : "");
            }
        }
        return data.isEmpty() ? "reverted" : data;
    }

    private static Function recordCall(String paymentRequestId, String payer, String payTo, BigInteger amountRaw,
                                       String hspTxSignature, String network) {
        return new Function("record", List.of(
                new Utf8String(paymentRequestId),
                new Address(payer),
                new Address(payTo),
                new Uint256(amountRaw),
                new Bytes32(toBytes32(hspTxSignature)),
                new Utf8String(network == null ? "" : network)),
                List.of());
    }

    /** HSP tx hash as bytes32: a 32-byte hex hash as-is, empty as zero, anything else hashed. */
    static byte[] toBytes32(String tx) {
        if (tx == null || tx.isBlank()) {
            return new byte[32];
        }
        if (tx.matches("^0x[0-9a-fA-F]{64}$")) {
            return Numeric.hexStringToByteArray(tx);
        }
        return Hash.sha3(tx.getBytes(StandardCharsets.UTF_8));
    }
}
