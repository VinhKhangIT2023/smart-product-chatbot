package thesis.webplatform.catalog.sync;

public final class CatalogSyncException extends RuntimeException {
    private final String code;
    private final boolean retryable;
    public CatalogSyncException(String code){this(code,false);}
    public CatalogSyncException(String code,boolean retryable){super(code);this.code=code;this.retryable=retryable;}
    public String code(){return code;}
    public boolean retryable(){return retryable;}
}
