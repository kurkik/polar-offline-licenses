/**
 * Checks offline keys (leases) issued by a polar-offline-licenses server, asks the server for leases, and keeps the
 * leases of license keys cached and renewed. See {@link io.github.kurkik.offlinelicenses}.
 */
module io.github.kurkik.offlinelicenses {
    requires transitive java.net.http;

    exports io.github.kurkik.offlinelicenses;
}
