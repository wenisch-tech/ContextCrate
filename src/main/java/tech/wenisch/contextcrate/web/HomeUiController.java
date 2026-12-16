package tech.wenisch.contextcrate.web;

import java.util.List;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import tech.wenisch.contextcrate.service.CrateAccessService;
import tech.wenisch.contextcrate.service.CrateOverviewService;
import tech.wenisch.contextcrate.service.CrateService;

@Controller
public class HomeUiController {
  private final CrateService crates;
  private final CrateOverviewService overview;
  private final CrateAccessService access;
  private tech.wenisch.contextcrate.service.SystemSettingsService systemSettings;
  private tech.wenisch.contextcrate.config.ContextCrateProperties properties;
  public HomeUiController(CrateService crates,CrateOverviewService overview,CrateAccessService access){
    this.crates=crates;this.overview=overview;this.access=access;
  }
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  void setBackendSupport(tech.wenisch.contextcrate.service.SystemSettingsService systemSettings,tech.wenisch.contextcrate.config.ContextCrateProperties properties){this.systemSettings=systemSettings;this.properties=properties;}
  @GetMapping("/login") String login(){return "login";}
  @GetMapping("/") String home(Model model){
    var accessible=crates.accessible();
    if(accessible.size()==1)return "redirect:/crates/"+accessible.getFirst().getId();
    if(access.currentUser().isOnboardingCrateCreationRequired())return "redirect:/crates/new";
    populate(model);return "crates";
  }
  @GetMapping("/crates") String list(Model model){
    // A new user whose onboarding requires a crate is taken straight to the wizard.
    if(access.currentUser().isOnboardingCrateCreationRequired())return "redirect:/crates/new";
    populate(model);return "crates";
  }
  @GetMapping("/crates/new") String newCrate(Model model){
    if(!crates.canCreate())return "redirect:/crates";
    populate(model);return "crate-new";
  }
  @PostMapping("/crates") String create(@RequestParam String name,@RequestParam(defaultValue="")String description,
      @RequestParam(defaultValue="DOCUMENT")tech.wenisch.contextcrate.domain.Crate.Kind kind){
    return "redirect:/crates/"+crates.create(name,description,null,kind).getId();
  }
  private void populate(Model model){
    List<CrateOverviewService.CrateCard> cards=overview.accessible();
    model.addAttribute("cards",cards);
    model.addAttribute("crates",cards.stream().map(CrateOverviewService.CrateCard::crate).toList());
    model.addAttribute("canCreateCrate",crates.canCreate());
    model.addAttribute("onboardingCrateCreationRequired",access.currentUser().isOnboardingCrateCreationRequired());
    model.addAttribute("isAdmin",access.isAdmin());
    model.addAttribute("currentUser",access.currentUser());
    // The creation wizard offers a dedicated storage / search backend only when the administrator allows it.
    var policy=systemSettings==null?null:systemSettings.current();
    BackendDialogModel.add(model,policy,properties);
  }
}
