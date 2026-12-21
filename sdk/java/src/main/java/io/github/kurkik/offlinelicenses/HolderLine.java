package io.github.kurkik.offlinelicenses;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/** Text shown to the user about who holds a license ({@code docs/validating.md}, "Showing the holder"). */
public final class HolderLine {
    private HolderLine() {
    }

    /**
     * The holder text: {@code name (email_masked)} when both are non-empty, else the name if present, else the masked
     * email if present, else empty.
     *
     * @param holder the holder
     * @return the holder text, never {@code null}
     */
    public static String holderText(Holder holder) {
        String name = holder.name();
        String email = holder.emailMasked();
        if (name != null && !name.isEmpty() && email != null && !email.isEmpty()) {
            return name + " (" + email + ")";
        }
        if (name != null) {
            return name;
        }
        return email != null ? email : "";
    }

    /**
     * A full holder line, for example
     * {@code Licensed to Jane D. (j•••@example.com) · Kurkik Review · offline until 2027-03-19}.
     *
     * @param lease the lease that passed the check
     * @param productName the product's name as shown to users
     * @param zone the time zone for the date
     * @return the line
     */
    public static String format(Lease lease, String productName, ZoneId zone) {
        String holder = holderText(lease.holder());
        LocalDate until = LocalDate.ofInstant(Instant.ofEpochSecond(lease.exp()), zone);
        return (holder.isEmpty() ? "Licensed" : "Licensed to " + holder)
                + " · " + productName + " · offline until " + until;
    }
}
