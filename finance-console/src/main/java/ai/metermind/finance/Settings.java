package ai.metermind.finance;

import java.util.Map;

/** Settings from environment variables. */
public record Settings(String user, String password, String webhookSecret) {
    public static Settings from(Map<String, String> env) {
        return new Settings(required(env, "FINANCE_USER"), required(env, "FINANCE_PASSWORD"),
                env.getOrDefault("METERMIND_WEBHOOK_SECRET", ""));
    }

    static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is not set");
        return value;
    }

    /** Keeps the password and the secret out of logs. */
    @Override
    public String toString() {
        return "Settings[user=" + user + "]";
    }
}
