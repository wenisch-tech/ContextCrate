package tech.wenisch.contextcrate.nextcloud;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tech.wenisch.contextcrate.domain.SourceConfiguration;
import tech.wenisch.contextcrate.util.InsecureSsl;

/**
 * The little of Nextcloud's WebDAV interface that is needed: who am I, what is in a folder, give me a file.
 * Redirects are not followed, so the password only ever reaches the host that was entered.
 */
public class NextcloudClient implements AutoCloseable {
  private static final String FILES = "/remote.php/dav/files/";
  private static final int ATTEMPTS = 3;

  /** A file or folder; {@code path} is relative to the root of the account, without slashes at either end. */
  public record Entry(String name, String path, boolean directory, long size) {}

  /** A refusal of the server, in words for the person who configured the source. */
  public static class NextcloudException extends IOException {
    public NextcloudException(String message) {
      super(message);
    }
  }

  private final String base;
  private final String authorization;
  private final HttpClient http;
  private String userId;

  public NextcloudClient(SourceConfiguration.Nextcloud source) {
    this.base = source.url();
    this.authorization = "Basic " + Base64.getEncoder().encodeToString(
        (source.username() + ":" + source.password()).getBytes(StandardCharsets.UTF_8));
    var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NEVER);
    if (source.trustAllCertificates() || InsecureSsl.globalTrustAll())
      builder.sslContext(InsecureSsl.trustAllContext());
    this.http = builder.build();
  }

  /** The entries of one folder; the empty path is the root of the account. */
  public List<Entry> list(String folder) throws IOException, InterruptedException {
    var response = propfind(fileUrl(folder), "1", "<d:resourcetype/><d:getcontentlength/>");
    List<Entry> entries = new ArrayList<>();
    for (Element item : elements(response, "response")) {
      String path = pathOf(text(item, "href"));
      if (path == null) continue;
      int slash = path.lastIndexOf('/');
      // Only direct children: the folder itself is part of the answer too.
      if (path.isEmpty() || !(slash < 0 ? "" : path.substring(0, slash)).equals(folder)) continue;
      String name = path.substring(slash + 1);
      if (name.equals("..") || name.equals(".")) continue;
      boolean directory = item.getElementsByTagNameNS("DAV:", "collection").getLength() > 0;
      String length = text(item, "getcontentlength");
      entries.add(new Entry(name, path, directory, length.isEmpty() ? -1 : Long.parseLong(length)));
    }
    entries.sort(Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Entry::name));
    return entries;
  }

  public InputStream open(String path) throws IOException, InterruptedException {
    return send(HttpRequest.newBuilder(URI.create(fileUrl(path))).GET(), 200);
  }

  /** Where a file is; also the identity of its document. */
  public String fileUrl(String path) throws IOException, InterruptedException {
    String url = base + FILES + encode(userId());
    if (path.isEmpty()) return url;
    for (String segment : path.split("/")) url += "/" + encode(segment);
    return url;
  }

  /** The name the files are stored under, which can differ from the one used to sign in. */
  private String userId() throws IOException, InterruptedException {
    if (userId == null) {
      var response = propfind(base + "/remote.php/dav/", "0", "<d:current-user-principal/>");
      var principal = elements(response, "current-user-principal");
      String href = principal.isEmpty() ? "" : text(principal.get(0), "href").replaceAll("/+$", "");
      if (href.isEmpty()) throw new NextcloudException("Signing in failed: check the user name and app password");
      userId = decode(href.substring(href.lastIndexOf('/') + 1));
    }
    return userId;
  }

  private org.w3c.dom.Document propfind(String url, String depth, String properties)
      throws IOException, InterruptedException {
    String body = "<?xml version=\"1.0\"?><d:propfind xmlns:d=\"DAV:\"><d:prop>" + properties
        + "</d:prop></d:propfind>";
    var request = HttpRequest.newBuilder(URI.create(url)).header("Depth", depth)
        .header("Content-Type", "application/xml")
        .method("PROPFIND", HttpRequest.BodyPublishers.ofString(body));
    try (var answer = send(request, 207)) {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(true);
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      return factory.newDocumentBuilder().parse(answer);
    } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException e) {
      throw new NextcloudException("The server did not answer like a Nextcloud: check the URL");
    }
  }

  private InputStream send(HttpRequest.Builder builder, int expected) throws IOException, InterruptedException {
    var request = builder.header("Authorization", authorization).header("User-Agent", "ContextCrate")
        .timeout(Duration.ofSeconds(120)).build();
    for (int attempt = 1;; attempt++) {
      HttpResponse<InputStream> response;
      try {
        response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      } catch (java.net.ConnectException e) {
        throw new NextcloudException("Cannot connect to " + base);
      }
      int status = response.statusCode();
      if (status == expected) return response.body();
      response.body().close();
      if ((status == 429 || status == 503) && attempt < ATTEMPTS) {
        long seconds = response.headers().firstValue("Retry-After").filter(v -> v.matches("\\d{1,4}"))
            .map(Long::parseLong).orElse(2L);
        Thread.sleep(Math.min(seconds, 10) * 1000);
        continue;
      }
      throw new NextcloudException(switch (status) {
        case 401 -> "Signing in failed (401): check the user name and app password";
        case 403 -> "Access denied (403)";
        case 404 -> "The folder or file does not exist (404)";
        case 429 -> "Nextcloud is limiting requests (429): try again later";
        case 503 -> "Nextcloud is unavailable or in maintenance mode (503)";
        case 301, 302, 307, 308 -> "The server redirects (" + status + "): enter the address it redirects to";
        default -> "Nextcloud answered with HTTP " + status;
      });
    }
  }

  /** The path below the account in an href of an answer, or {@code null} for anything else. */
  private static String pathOf(String href) {
    int files = href.indexOf(FILES);
    if (files < 0) return null;
    String rest = href.substring(files + FILES.length());
    int slash = rest.indexOf('/');
    return slash < 0 ? "" : decode(rest.substring(slash + 1)).replaceAll("/+$", "");
  }

  private static String encode(String segment) {
    return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static String decode(String value) {
    return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
  }

  private static List<Element> elements(org.w3c.dom.Document document, String name) {
    NodeList found = document.getElementsByTagNameNS("DAV:", name);
    List<Element> elements = new ArrayList<>();
    for (int i = 0; i < found.getLength(); i++) elements.add((Element) found.item(i));
    return elements;
  }

  private static String text(Element parent, String name) {
    NodeList found = parent.getElementsByTagNameNS("DAV:", name);
    return found.getLength() == 0 ? "" : found.item(0).getTextContent().strip();
  }

  @Override
  public void close() {
    http.close();
  }
}
