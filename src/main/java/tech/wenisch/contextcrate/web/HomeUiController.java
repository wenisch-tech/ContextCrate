package tech.wenisch.contextcrate.web;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import tech.wenisch.contextcrate.config.OidcClientConfig;
import tech.wenisch.contextcrate.service.CrateAccessService;
import tech.wenisch.contextcrate.service.CrateOverviewService;
import tech.wenisch.contextcrate.service.CrateService;

@Controller
public class HomeUiController {
  private final CrateService crates;
  private final CrateOverviewService overview;
  private final CrateAccessService access;
  private tech.wenisch.contextcrate.config.ContextCrateProperties properties;
  public HomeUiController(CrateService crates,CrateOverviewService overview,CrateAccessService access){
    this.crates=crates;this.overview=overview;this.access=access;
  }
  @Autowired(required=false)
  void setBackendSupport(tech.wenisch.contextcrate.config.ContextCrateProperties properties){this.properties=properties;}
  private boolean oidcEnabled, hideLocalLogin, autoLogin;
  private Environment environment;
  private String oidcButtonLabel;
  private ObjectProvider<ClientRegistrationRepository> registrations;
  @Autowired
  void setLoginOptions(
      @Value("${contextcrate.security.oidc.enabled:false}") boolean oidcEnabled,
      @Value("${contextcrate.security.oidc.hide-local-login:false}") boolean hideLocalLogin,
      @Value("${contextcrate.security.oidc.button-label:}") String oidcButtonLabel,
      @Value("${contextcrate.security.oidc.auto-login:false}") boolean autoLogin,
      ObjectProvider<ClientRegistrationRepository> registrations,
      Environment environment){
    this.registrations=registrations;this.autoLogin=autoLogin;this.environment=environment;
    this.oidcEnabled=oidcEnabled;this.hideLocalLogin=hideLocalLogin;this.oidcButtonLabel=oidcButtonLabel;
  }
  @GetMapping("/login") String login(@RequestParam Map<String,String> query,Principal user,Model model){
    // Never after a failed sign-in, which would loop, nor on /login?local, the way to the local form.
    boolean direct=automaticSignIn()&&user==null
        &&!query.containsKey("error")&&!query.containsKey("oidcError")&&!query.containsKey("local");
    boolean hide=oidcEnabled&&hideLocalLogin;
    // The provider is only asked when that decides something.
    boolean unavailable=(direct||hide)&&!singleSignOnAvailable();
    if(direct&&!unavailable)return "redirect:/oauth2/authorization/keycloak";
    model.addAttribute("oidcEnabled",oidcEnabled);
    // Without a working single sign-on the form is the only way in, so it is not hidden then.
    model.addAttribute("localLogin",!hide||unavailable);
    model.addAttribute("oidcUnavailable",unavailable);
    model.addAttribute("oidcButtonLabel",oidcButtonLabel==null||oidcButtonLabel.isBlank()?"Sign in with Keycloak":oidcButtonLabel.strip());
    return "login";
  }
  /** Where signing out leads: a page that stays, as the sign-in page may send the browser straight back in. */
  @GetMapping("/logged-out") String loggedOut(Principal user,Model model){
    if(user!=null)return "redirect:/";
    model.addAttribute("localAccountLink",automaticSignIn()&&!hideLocalLogin);
    return "logged-out";
  }
  private boolean automaticSignIn(){
    return oidcEnabled&&autoLogin&&OidcClientConfig.isOnlyProvider(environment);
  }
  private boolean singleSignOnAvailable(){
    var repository=registrations.getIfAvailable();
    return repository!=null&&repository.findByRegistrationId("keycloak")!=null;
  }
  @GetMapping("/") String home(Model model){
    var accessible=crates.accessible();
    if(accessible.size()==1)return "redirect:/crates/"+accessible.getFirst().getId();
    if(crates.onboardingCrateRequired())return "redirect:/crates/new";
    populate(model);return "crates";
  }
  @GetMapping("/crates") String list(Model model){
    // A new user whose onboarding requires a crate is taken straight to the wizard.
    if(crates.onboardingCrateRequired())return "redirect:/crates/new";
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
    String refusal=crates.createRefusal();
    model.addAttribute("canCreateCrate",refusal==null);
    model.addAttribute("createRefusal",refusal);
    model.addAttribute("onboardingCrateCreationRequired",crates.onboardingCrateRequired());
    model.addAttribute("isAdmin",access.isAdmin());
    model.addAttribute("currentUser",access.currentUser());
    // The creation wizard offers a dedicated storage / search backend only when the user's role allows it.
    BackendDialogModel.add(model,crates.callerPermissions(),properties);
  }
}
