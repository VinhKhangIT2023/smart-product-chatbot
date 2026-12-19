package thesis.webplatform.mail;

import java.net.URI;

/** Only configured origin supplies mail links; browser Host/forwarded headers never enter this value. */
public final class MailLinkFactory {
    private final URI base;
    public MailLinkFactory(String configuredBase) {
        try {
            var parsed=URI.create(configuredBase);
            boolean allowedScheme="https".equalsIgnoreCase(parsed.getScheme()) || "http".equalsIgnoreCase(parsed.getScheme())
                    && ("localhost".equalsIgnoreCase(parsed.getHost()) || "127.0.0.1".equals(parsed.getHost()));
            if (!allowedScheme || parsed.getHost()==null || parsed.getUserInfo()!=null || parsed.getQuery()!=null
                    || parsed.getFragment()!=null || (parsed.getPath()!=null && !parsed.getPath().isEmpty() && !parsed.getPath().equals("/"))) {
                throw new IllegalArgumentException("Invalid trusted mail base URL.");
            }
            base=URI.create(parsed.toString().replaceAll("/+$","")+"/");
        } catch (IllegalArgumentException e) { throw new IllegalArgumentException("Invalid trusted mail base URL."); }
    }
    public String link(TokenPurpose purpose,TokenCodec.Minted token) {
        return base.resolve(purpose.path()+"?token="+token.rawForTransport()).toASCIIString();
    }
}
