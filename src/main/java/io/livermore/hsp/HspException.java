package io.livermore.hsp;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class HspException extends RuntimeException {

    public static final String QUOTE_EXPIRED = "30043";
    private static final Pattern CODE = Pattern.compile("\\b(3\\d{4})\\b");

    private final String code;
    /** True when we cannot know whether the call took effect (timeout, connection drop). */
    private final boolean uncertain;

    public HspException(String code, String message, boolean uncertain) {
        super(message);
        this.code = code;
        this.uncertain = uncertain;
    }

    public HspException(String code, String message, boolean uncertain, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.uncertain = uncertain;
    }

    public static HspException fromToolError(String text) {
        Matcher m = CODE.matcher(text == null ? "" : text);
        return new HspException(m.find() ? m.group(1) : "TOOL_ERROR", text, false);
    }

    public String code() {
        return code;
    }

    public boolean uncertain() {
        return uncertain;
    }

    public boolean isQuoteExpired() {
        return QUOTE_EXPIRED.equals(code)
                || (getMessage() != null && getMessage().contains(QUOTE_EXPIRED));
    }

    public boolean looksLikeNotFound() {
        String msg = getMessage() == null ? "" : getMessage().toLowerCase();
        return msg.contains("not found") || msg.contains("not_found") || msg.contains("no payment");
    }
}
