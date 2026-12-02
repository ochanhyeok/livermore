package io.livermore.admin;

import io.livermore.chain.SettlementRegistryClient;
import io.livermore.config.Json;
import io.livermore.config.LivermoreProperties;
import io.livermore.hsp.HspGateway;
import io.livermore.hsp.MockHspGateway;
import io.livermore.payment.PaymentRepository;
import io.livermore.wallet.BalanceChecker;
import io.livermore.wallet.PayerWallet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
public class AdminController {

    private final HspGateway hsp;
    private final PaymentRepository payments;
    private final PayerWallet wallet;
    private final BalanceChecker balances;
    private final SettlementRegistryClient registry;
    private final LivermoreProperties props;

    public AdminController(HspGateway hsp, PaymentRepository payments, PayerWallet wallet, BalanceChecker balances,
                           SettlementRegistryClient registry, LivermoreProperties props) {
        this.hsp = hsp;
        this.payments = payments;
        this.wallet = wallet;
        this.balances = balances;
        this.registry = registry;
        this.props = props;
    }

    /** Live MCP tool list and input schemas: check argument names here before the first real payment. */
    @GetMapping("/hsp/tools")
    public Object tools() {
        return Json.plain(hsp.describeTools());
    }

    @GetMapping("/hsp/chain-config")
    public Object chainConfig() {
        var cfg = hsp.getChainConfig();
        return Map.of("raw", Json.plain(cfg.raw()), "parsed_tokens", cfg.tokens());
    }

    /** The "exactly once" scoreboard. */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hsp_mode", hsp.mode());
        out.put("merchant_name", props.merchantName());
        out.put("payer", wallet.address());
        out.put("payer_key_ephemeral", wallet.ephemeral());
        out.put("auto_approve", props.payer().autoApprove());
        out.put("balance_check", balances.enabled());
        out.put("registry", registry.enabled() ? registry.registryAddress() : "disabled");
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (Object[] row : payments.countByStatus()) {
            byStatus.put(String.valueOf(row[0]), (Long) row[1]);
        }
        out.put("payments_by_status", byStatus);
        out.put("submit_payment_calls", payments.totalSubmitCalls());
        out.put("payments_submitted_more_than_once", payments.paymentsWithMultipleSubmitCalls());
        if (hsp instanceof MockHspGateway mock) {
            out.put("mock_gateway_view", Json.plain(mock.stats()));
        }
        return out;
    }
}
