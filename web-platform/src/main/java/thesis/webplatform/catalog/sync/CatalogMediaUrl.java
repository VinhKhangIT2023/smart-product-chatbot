package thesis.webplatform.catalog.sync;

import thesis.webplatform.catalog.CatalogSourceReader;

/** Wire metadata only: the AI never fetches these URLs. */
public final class CatalogMediaUrl {
    private CatalogMediaUrl() {}
    public static boolean valid(String value) {
        return value != null && (CatalogSourceReader.safeHttps(value) || value.matches(
                "/media/[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"));
    }
}
