package thesis.webplatform;

import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.*;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import thesis.webplatform.account.*;
import thesis.webplatform.cart.CartLoginSuccessHandler;
import thesis.webplatform.catalog.admin.*;
import thesis.webplatform.media.*;
import thesis.webplatform.config.*;
import tools.jackson.databind.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Actual Thymeleaf/security and synthetic services only; never loads a DB profile. */
@WebMvcTest(value={CatalogAdminController.class,CatalogAdminUiController.class,MediaController.class},properties="thesis.media.enabled=true")
@Import({SecurityConfig.class,PasswordConfig.class}) @ActiveProfiles("web-foundation-test")
class AdminCatalogUiTest {
 @Autowired MockMvc mvc; @Autowired ObjectMapper json;
 @Autowired CatalogAdminController controller;
 @MockitoBean UserDetailsService users; @MockitoBean AccountRepository accounts; @MockitoBean CartLoginSuccessHandler login;
 @MockitoBean CatalogAdminReadService reads; @MockitoBean CatalogAdminStockService stock;
 @MockitoBean CatalogArchiveService archive;
 @MockitoBean CatalogAdminCategoryService categories; @MockitoBean CatalogAdminProductService products;
 @MockitoBean MediaMetadataService metadata; @MockitoBean MediaService media;
 final String id="SYNTHETIC_C3",cat="aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",asset="bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
 AccountPrincipal admin;
 AccountPrincipal principal(long id,long rev,Account.Role role,boolean forced){var p=mock(AccountPrincipal.class);var a=mock(Account.class);when(p.id()).thenReturn(id);when(p.role()).thenReturn(role);when(p.securityRevision()).thenReturn(rev);when(p.getUsername()).thenReturn("synthetic@example.invalid");when(p.mustChangePassword()).thenReturn(forced);when(p.isCurrent(a)).thenReturn(true);doReturn(List.of(new SimpleGrantedAuthority("ROLE_"+role.name()))).when(p).getAuthorities();when(accounts.findById(id)).thenReturn(Optional.of(a));return p;}
 @BeforeEach void fixture(){admin=principal(91,1,Account.Role.ADMIN,false);
  var product=new CatalogAdminReadService.Product(id,"DATASET1","Sản phẩm tổng hợp <script>chỉ là text</script>",cat,"Nhà bếp > Cốc","USD_DERIVED","23.99",null,"9007199254740993",false,"9007199254740993","2","9007199254740991","9007199254740993","1");
  when(reads.list(any(),any())).thenReturn(new CatalogAdminReadService.Page(List.of(product),23,0,20,"AVAILABLE"));
  when(reads.previewImages(any(),anyList(),anyBoolean())).thenReturn(Map.of(id,"/api/admin/media/"+asset));
  when(reads.categories(any())).thenReturn(List.of(new CatalogAdminReadService.Category(cat,"Cốc","Nhà bếp > Cốc",null,"ACTIVE")));
  when(reads.detail(any(),eq(id))).thenReturn(new CatalogAdminReadService.Detail(product,"Mô tả tổng hợp",json.createObjectNode().put("brand","C3 fixture"),List.of(new CatalogAdminReadService.Media(asset,null,0,"STAGED"))));
  when(metadata.list(any(),anyInt(),anyInt())).thenReturn(new MediaMetadataService.Page(List.of(new MediaMetadataService.Choice(asset,"image/png",1234,"STAGED","/api/admin/media/"+asset)),1,0,100));
 }
 String render(String path,String name) throws Exception {String body=mvc.perform(get(path).with(user(admin))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();String target=System.getProperty("s05.renderDir");if(target!=null){Path dir=Path.of(target).toAbsolutePath().normalize();if(!dir.toString().contains("2026-10-26-M8-5-S05"))throw new IllegalArgumentException();Files.createDirectories(dir);body=body.replaceAll("(name=\"_csrf\"[^>]*value=\")[^\"]*","$1fixture-csrf").replace("</body>","<p class=\"fixture-marker\" style=\"position:fixed;bottom:0;left:0;z-index:100;background:#dce9f4;color:#242b33;padding:4px;margin:0;font-size:12px\">Fixture · Thymeleaf thực / services tổng hợp · không tài khoản live</p></body>");Files.writeString(dir.resolve(name+".html"),body);}return body;}
 @Test void templatesRenderEscapedProductsGroupedFormsAndPrivateMedia() throws Exception {
  assertThat(render("/admin/products?keyword=cup&source=DATASET1&page=0","products")).contains("&lt;script&gt;","Xóa sản phẩm","Đã xóa").doesNotContain("<script>chỉ là text");
  render("/admin/products/"+id+"/edit","edit");render("/admin/products/new","new");render("/admin/media","media");
  verifyNoInteractions(stock,categories,products,media);
 }
 @Test void archivePagesRequireConfirmationAndPostRequiresAdminAndCsrf() throws Exception {
  var category=new CatalogAdminReadService.Category(cat,"Cốc","Nhà bếp > Cốc",null,"PENDING");
  when(reads.categories(admin,false)).thenReturn(List.of(category));
  when(reads.category(admin,cat)).thenReturn(category);
  assertThat(render("/admin/categories?keyword=Cốc","categories")).contains("Xóa danh mục");
  String categoryPath="/admin/categories/"+cat+"/archive",productPath="/admin/products/"+id+"/archive";
  assertThat(render(categoryPath,"category-archive")).contains("Xóa danh mục?","Xác nhận xóa","name=\"_csrf\"");
  assertThat(render(productPath,"product-archive")).contains("Xóa sản phẩm?","Xác nhận xóa","9007199254740993","name=\"_csrf\"");
  mvc.perform(post(categoryPath).with(user(admin))).andExpect(status().isForbidden());
  mvc.perform(post(productPath).with(user(principal(92,1,Account.Role.MEMBER,false))).with(csrf()).param("expected_revision","1"))
    .andExpect(status().isForbidden());
  verifyNoInteractions(archive);
  mvc.perform(post(productPath).with(user(admin)).with(csrf()).param("expected_revision","9007199254740993"))
    .andExpect(redirectedUrl("/admin/products"));
  mvc.perform(post(categoryPath).with(user(admin)).with(csrf())).andExpect(redirectedUrl("/admin/categories"));
  verify(archive).product(admin,id,9007199254740993L);
  verify(archive).category(admin,cat);
 }
 @Test void permissionsAndCsrfRemainRequired() throws Exception {
  mvc.perform(get("/admin/products")).andExpect(status().isUnauthorized());
  mvc.perform(get("/admin/products").with(user(principal(92,1,Account.Role.MEMBER,false)))).andExpect(status().isForbidden());
  mvc.perform(get("/admin/products").with(user(principal(93,1,Account.Role.ADMIN,true)))).andExpect(status().isForbidden());
  mvc.perform(post("/api/admin/products").with(user(admin)).contentType("application/json").content("{}")).andExpect(status().isForbidden());
  verifyNoInteractions(stock,categories,products,media);
 }
 final String tab="11111111-1111-4111-8111-111111111111";
 String url(){return "/api/admin/catalog-ui?tab="+tab;}
 JsonNode state(MockHttpSession session,AccountPrincipal actor) throws Exception {return json.readTree(mvc.perform(get(url()).session(session).with(user(actor))).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse().getContentAsString()).path("data");}
 String payload(JsonNode state,String slot,Object value){return json.writeValueAsString(Map.of("scope",state.path("scope").asString(),"revision",state.path("revision").longValue(),"slot",slot,"value",value));}
 ResultActions save(MockHttpSession s,AccountPrincipal p,String body) throws Exception{return mvc.perform(put(url()).session(s).with(user(p)).with(csrf()).contentType("application/json").content(body));}
 Map<String,Object> draft(){var v=new LinkedHashMap<String,Object>();v.put("fields",Map.of("title","Bản nhập tổng hợp", "expected_revision","9007199254740993"));v.put("attempt","{\"expected_revision\":9007199254740993}");v.put("outcome","unknown");return v;}
 @Test void draftAndExactPendingPayloadSurviveReloadWithoutDispatch() throws Exception {var s=new MockHttpSession();var first=state(s,admin);save(s,admin,payload(first,"form:"+id,draft())).andExpect(status().isOk());var next=state(s,admin);assertThat(next.path("entries").path("form:"+id).path("attempt").asString()).isEqualTo("{\"expected_revision\":9007199254740993}");verifyNoInteractions(products,stock,categories,media);}
 @Test void tabsOwnerRevisionAndStaleCasFenceDrafts() throws Exception {var s=new MockHttpSession();var first=state(s,admin);save(s,admin,payload(first,"form:"+id,draft())).andExpect(status().isOk());save(s,admin,payload(first,"form:"+id,draft())).andExpect(status().isConflict());mvc.perform(get("/api/admin/catalog-ui?tab="+cat).session(s).with(user(admin))).andExpect(jsonPath("$.data.entries").isEmpty());var other=principal(92,1,Account.Role.ADMIN,false);assertThat(state(s,other).path("entries").isEmpty()).isTrue();save(s,other,payload(first,"form:"+id,draft())).andExpect(status().isConflict());var changed=principal(92,2,Account.Role.ADMIN,false);assertThat(state(s,changed).path("entries").isEmpty()).isTrue();verifyNoInteractions(products,stock,categories,media);}
 @Test void uiEndpointRequiresAdminCsrfAndRejectsUnknownFields() throws Exception {var s=new MockHttpSession();mvc.perform(get(url())).andExpect(status().isUnauthorized());mvc.perform(get(url()).with(user(principal(92,1,Account.Role.MEMBER,false)))).andExpect(status().isForbidden());mvc.perform(put(url()).with(user(admin)).contentType("application/json").content("{}")).andExpect(status().isForbidden());var first=state(s,admin);var bad=new LinkedHashMap<>(draft());bad.put("fields",Map.of("password","never-store"));save(s,admin,payload(first,"category",bad)).andExpect(status().isUnprocessableEntity());save(s,admin,payload(first,"unexpected",draft())).andExpect(status().isUnprocessableEntity());mvc.perform(get(url()).with(user(principal(93,1,Account.Role.ADMIN,true)))).andExpect(status().isForbidden());}
 @Test void boundedTabsDeletionStrictJsonAndAuthorizationStayIndependent() throws Exception {var s=new MockHttpSession();var first=state(s,admin);save(s,admin,payload(first,"list","/admin/products?keyword=cup&page=2")).andExpect(status().isOk());var next=state(s,admin);String clear="{\"scope\":\""+next.path("scope").asString()+"\",\"revision\":"+next.path("revision").longValue()+",\"slot\":\"list\",\"value\":null}";save(s,admin,clear).andExpect(status().isOk());assertThat(state(s,admin).path("entries").isEmpty()).isTrue();save(s,admin,clear+"{}").andExpect(status().isUnprocessableEntity());for(int i=0;i<3;i++)mvc.perform(get("/api/admin/catalog-ui?tab="+new UUID(0,i)).session(s).with(user(admin))).andExpect(status().isOk());mvc.perform(get("/api/admin/catalog-ui?tab="+cat).session(s).with(user(admin))).andExpect(status().isConflict());verify(reads,atLeastOnce()).authorizeUi(admin);verifyNoInteractions(products,stock,categories,media);}
 @Test void closedSessionOwnerCannotBeResetByLateOldRequest() throws Exception {var s=new MockHttpSession();state(s,admin);var other=principal(92,1,Account.Role.ADMIN,false);var c=org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();c.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(other,null,other.getAuthorities()));s.setAttribute(org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,c);mvc.perform(get(url()).session(s).with(user(admin))).andExpect(status().isOk());
  // Direct invocation covers a request authenticated before another request replaced session context.
  var req=new MockHttpServletRequest();req.setSession(s);s.setAttribute(org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,c);var ui=new CatalogAdminUiController(reads);assertThatThrownBy(()->ui.get(admin,tab,req)).isInstanceOf(thesis.webplatform.catalog.CatalogRequestException.class);
 }
 @Test void boundedEntryStoreRejectsSeventhWithoutEvictingUnknown() throws Exception {var s=new MockHttpSession();for(int i=0;i<6;i++)save(s,admin,payload(state(s,admin),"form:ITEM_"+i,draft())).andExpect(status().isOk());save(s,admin,payload(state(s,admin),"form:ITEM_6",draft())).andExpect(status().isConflict());assertThat(state(s,admin).path("entries").size()).isEqualTo(6);var bad=new LinkedHashMap<>(draft());bad.put("attempt","{\"password\":\"forbidden\",\"expected_revision\":1}");save(s,admin,payload(state(s,admin),"form:ITEM_0",bad)).andExpect(status().isUnprocessableEntity());verifyNoInteractions(products,stock,categories,media);}
 @Test void mediaDisabledPreservesAttachedAssetsForEditing() throws Exception {org.springframework.test.util.ReflectionTestUtils.setField(controller,"mediaEnabled",false);try{String body=render("/admin/products/"+id+"/edit","edit-media-off");assertThat(body).contains("name=\"asset_0\"",asset).doesNotContain("data-image-pick", "id=\"refresh-media\"");}finally{org.springframework.test.util.ReflectionTestUtils.setField(controller,"mediaEnabled",true);}}
 @Test void actualApiPreservesBigintStockAndCatalogBodyBeforeService() throws Exception {when(stock.adjust(any(),eq(id),any(),any())).thenReturn(new CatalogAdminStockService.Stock(id,"9007199254740995","2","9007199254740993","9007199254740994"));mvc.perform(post("/api/admin/products/"+id+"/stock").with(user(admin)).with(csrf()).contentType("application/json").content("{\"on_hand\":9007199254740995,\"expected_stock_version\":9007199254740993,\"reason\":\"kiểm đếm tổng hợp\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.on_hand").value("9007199254740995"));verify(stock).adjust(any(),eq(id),argThat(i->i.onHand()==9007199254740995L&&i.expectedVersion()==9007199254740993L),any());}
}
