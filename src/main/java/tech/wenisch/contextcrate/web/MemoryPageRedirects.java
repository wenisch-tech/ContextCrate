package tech.wenisch.contextcrate.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.repository.CrateRepository;
import tech.wenisch.contextcrate.service.CrateAccessService;

/**
 * Memory crates have no sources, chat or evaluation pages: opening one by its address leads to the memory instead. Only
 * the pages are affected; the APIs behind them keep working.
 */
@Component
class MemoryPageRedirects implements WebMvcConfigurer, HandlerInterceptor {
  private final ObjectProvider<CrateRepository> crates;
  private final ObjectProvider<CrateAccessService> access;

  MemoryPageRedirects(ObjectProvider<CrateRepository> crates, ObjectProvider<CrateAccessService> access) {
    this.crates = crates;
    this.access = access;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(this).addPathPatterns("/crates/*/chat", "/crates/*/chat/**", "/crates/*/sources",
        "/crates/*/sources/**", "/crates/*/extractions", "/crates/*/extractions/**", "/crates/*/evaluation",
        "/crates/*/evaluation/**", "/crates/*/knowledge-graph");
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
    if (!"GET".equals(request.getMethod())
        || !(request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> variables)) return true;
    UUID crateId;
    try {
      crateId = UUID.fromString(String.valueOf(variables.get("crateId")));
      // Whoever may not see the crate gets the page's own answer, which says nothing about the kind of crate.
      access.getObject().require(crateId, CrateMember.Role.VIEWER);
    } catch (RuntimeException notAllowed) {
      return true;
    }
    boolean memory = crates.getObject().findById(crateId).map(crate -> crate.getKind() == Crate.Kind.MEMORY).orElse(false);
    if (!memory) return true;
    String page = request.getRequestURI().endsWith("/knowledge-graph") ? "/memory/graph" : "/memory";
    response.sendRedirect(request.getContextPath() + "/crates/" + crateId + page);
    return false;
  }
}
