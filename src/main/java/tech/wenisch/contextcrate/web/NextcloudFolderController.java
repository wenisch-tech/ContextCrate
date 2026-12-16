package tech.wenisch.contextcrate.web;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import tech.wenisch.contextcrate.backend.EndpointGuard;
import tech.wenisch.contextcrate.domain.ConnectorType;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.domain.SourceConfiguration;
import tech.wenisch.contextcrate.nextcloud.NextcloudClient;
import tech.wenisch.contextcrate.service.CrateAccessService;
import tech.wenisch.contextcrate.service.SourceConfigurationCodec;
import tech.wenisch.contextcrate.service.SourceService;

/**
 * The folder browser of the source form. A stored password never reaches the browser, so the form of an
 * existing source sends none; the stored one is then used, but only for the server and user it was stored with.
 */
@Controller
public class NextcloudFolderController {
  private final CrateAccessService access;
  private final SourceService sources;
  private final SourceConfigurationCodec codec;
  private final EndpointGuard guard;

  public NextcloudFolderController(CrateAccessService access, SourceService sources,
      SourceConfigurationCodec codec, EndpointGuard guard) {
    this.access = access;
    this.sources = sources;
    this.codec = codec;
    this.guard = guard;
  }

  @PostMapping("/crates/{crateId}/sources/nextcloud/folders")
  @ResponseBody
  ResponseEntity<Map<String, Object>> folders(@PathVariable UUID crateId,
      @RequestParam(defaultValue = "") String url, @RequestParam(defaultValue = "") String username,
      @RequestParam(defaultValue = "") String password, @RequestParam(defaultValue = "") String folder,
      @RequestParam(defaultValue = "false") boolean trustAllCertificates,
      @RequestParam(required = false) UUID sourceId) throws InterruptedException {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    var login = new SourceConfiguration.Nextcloud(url, username, password, folder, trustAllCertificates);
    if (login.password() == null && sourceId != null) {
      var source = sources.require(crateId, sourceId);
      if (source.getConnectorType() == ConnectorType.NEXTCLOUD) {
        var stored = codec.read(source.getConfigurationJson(), source.getConnectorType()).nextcloud();
        if (login.sameLogin(stored)) login = login.withPassword(stored.password());
      }
    }
    if (login.url().isEmpty() || login.username().isEmpty() || login.password() == null)
      return error("Enter the Nextcloud URL, user name and app password first");
    try {
      guard.check(login.url(), false);
      try (var client = new NextcloudClient(login)) {
        List<Map<String, String>> folders = client.list(login.folder()).stream()
            .filter(NextcloudClient.Entry::directory)
            .map(entry -> Map.of("name", entry.name(), "path", entry.path()))
            .toList();
        return ResponseEntity.ok(Map.of("folder", login.folder(), "folders", folders));
      }
    } catch (IllegalArgumentException e) {
      return error(e.getMessage());
    } catch (NextcloudClient.NextcloudException e) {
      return error(e.getMessage());
    } catch (IOException e) {
      return error("Nextcloud could not be reached: " + e.getClass().getSimpleName());
    }
  }

  private static ResponseEntity<Map<String, Object>> error(String message) {
    return ResponseEntity.badRequest().body(Map.of("error", message));
  }
}
