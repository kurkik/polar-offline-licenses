package io.github.kurkik.offlinelicenses;

/**
 * Who a lease was issued to: the {@code holder} claim. Products show it, so a shared key is visible.
 *
 * @param name the customer's name, or {@code null} when the server omitted it
 * @param emailMasked the masked email, such as {@code j•••@example.com}, or {@code null}
 */
public record Holder(String name, String emailMasked) {

    /**
     * The holder text: {@code name (email_masked)}, or whichever of the two exists, or empty. For example
     * {@code Jane D. (j•••@example.com)}. Products build their holder line around it.
     *
     * @return the holder text, never {@code null}
     */
    public String text() {
        return HolderLine.holderText(this);
    }
}
