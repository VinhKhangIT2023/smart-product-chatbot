package thesis.webplatform.cart;

import thesis.webplatform.account.AccountPrincipal;

/** Constructed only from the authenticated principal or a validated server cookie. */
public record CartOwner(AccountPrincipal account,String guestHash) {
    public CartOwner {if((account==null)==(guestHash==null)||guestHash!=null&&!guestHash.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("Invalid server cart owner.");}
    @Override public String toString(){return "CartOwner[redacted]";}
}
