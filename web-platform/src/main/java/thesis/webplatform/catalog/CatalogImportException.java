package thesis.webplatform.catalog;

public class CatalogImportException extends RuntimeException {
    private final String code;
    private final long row;
    public CatalogImportException(String code, long row) {
        super("Catalog import rejected: " + code + "; row=" + row);
        this.code=code; this.row=row;
    }
    public String code() { return code; }
    public long row() { return row; }
}
