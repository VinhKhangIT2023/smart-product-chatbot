package thesis.webplatform.catalog;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;

@Controller
public class HomeController {
    private final CatalogReadService catalog;
    public HomeController(CatalogReadService catalog) { this.catalog = catalog; }
    @GetMapping("/")
    public String home(Model model, HttpServletResponse response) {
        try {
            // Same published source and stable ID ordering as the catalog, not a fabricated ranking.
            model.addAttribute("catalog", catalog.list(new CatalogReadService.Filter("", null, null, null, 0, 6)));
        } catch (CatalogRequestException | DataAccessException unavailable) {
            response.setStatus(503);
            model.addAttribute("catalogError", true);
        }
        return "home";
    }
}
