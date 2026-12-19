package thesis.webplatform.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import thesis.webplatform.catalog.admin.CatalogAdminReadService;
import tools.jackson.databind.ObjectMapper;

class CategoryLabelsTest {
    private static final String SOURCE = "Home & Kitchen > Bath > Bath Rugs";
    private static final String DISPLAY = "Nhà cửa và nhà bếp > Phòng tắm > Thảm phòng tắm";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void optionAndHistoricalCardHaveTheSameLabelWithoutChangingSourceFields() {
        var category = new CatalogReadService.Category("category-a", "Bath Rugs", SOURCE);
        var option = json.valueToTree(category);
        assertThat(option.path("category_id").asString()).isEqualTo("category-a");
        assertThat(option.path("normalized_path").asString()).isEqualTo(SOURCE);
        assertThat(option.path("category_display_path").asString()).isEqualTo(DISPLAY);

        var history = json.readValue("""
                {"product_id":"SKU-1","category_id":"category-a","category_path":"Home & Kitchen > Bath > Bath Rugs",
                 "effective_price_vnd":"25000","generation_id":"original-generation"}
                """, CatalogReadService.Card.class);
        var card = json.valueToTree(history);
        assertThat(card.path("category_display_path").asString()).isEqualTo(DISPLAY);
        assertThat(card.path("category_path").asString()).isEqualTo(SOURCE);
        assertThat(card.path("effective_price_vnd").asString()).isEqualTo("25000");
        assertThat(card.path("generation_id").asString()).isEqualTo("original-generation");
        assertThat(json.readValue(json.writeValueAsString(history), CatalogReadService.Card.class)).isEqualTo(history);
    }

    @Test
    void sameSourceNameUsesItsOwnTaxonomyContext() {
        assertThat(CategoryLabels.displayPath("Home & Kitchen > Kitchen & Dining > Cookware > Lids"))
                .endsWith("Nắp nồi chảo");
        assertThat(CategoryLabels.displayPath("Home & Kitchen > Kitchen & Dining > Cookware > Canning > Lids"))
                .endsWith("Nắp lọ bảo quản thực phẩm");
    }

    @Test
    void newLocalCategoryFallsBackToItsNameAndAdminCanCompareOriginalPath() {
        assertThat(CategoryLabels.displayPath("Home & Kitchen > Đồ bếp demo M3"))
                .isEqualTo("Nhà cửa và nhà bếp > Đồ bếp demo M3");
        assertThat(CategoryLabels.displayPath("Đồ bếp demo M3")).isEqualTo("Đồ bếp demo M3");
        assertThat(CategoryLabels.displayPath(null)).isNull();
        var category = new CatalogAdminReadService.Category("category-a", "Bath Rugs", SOURCE, "parent", "ACTIVE");
        assertThat(category.displayPath()).isEqualTo(DISPLAY + " (" + SOURCE + ")");
    }
}
