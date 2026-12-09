package eu.wohlben.qits.deployments.deployments.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.deployments.deployments.entity.PdPublicDeclaration;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * Reads and stores a released version's {@code .config/qits/public.yml} (qits-3262), {@link
 * EgressDeclarations}' mechanism for another file: read at the release tag beside deployments.yml,
 * one row per (application, version). A file that is absent claims nothing; a refused or unreadable
 * one is recorded with its reason and claims nothing. It never fails the deployment.
 */
@ApplicationScoped
public class PublicDeclarations {

  private static final Logger LOG = Logger.getLogger(PublicDeclarations.class);

  private static final ObjectMapper JSON = new ObjectMapper();

  @Inject SpecSource specs;

  /** Reads {@code path} at {@code version}'s tag and stores what it claims. Never throws. */
  public void record(
      RepositoryRef repository, String applicationName, String version, String path) {
    try {
      String source = path + " of " + applicationName + "@" + version;
      List<PublicDeclarationParser.Claim> claims = null;
      String refused = null;
      try {
        Optional<String> text = specs.readText(repository, SpecSource.tagRev(version), path);
        claims = text.isEmpty() ? List.of() : PublicDeclarationParser.parse(text.get(), source);
      } catch (RuntimeException e) {
        if (SpecException.isRetryable(e) && exists(applicationName, version)) {
          LOG.warnf(
              "Could not read %s again; keeping what that version claimed when it was first read:"
                  + " %s",
              source, e.getMessage());
          return;
        }
        refused = e.getMessage() == null ? e.toString() : e.getMessage();
        LOG.warnf("%s claims no public path — the deployment goes ahead without: %s", source, refused);
      }
      store(applicationName, version, claims, refused);
      if (claims != null && !claims.isEmpty()) {
        LOG.infof(
            "%s claims the public prefixes %s",
            source,
            String.join(", ", claims.stream().map(PublicDeclarationParser.Claim::prefix).toList()));
      }
    } catch (RuntimeException e) {
      LOG.errorf(
          e,
          "Could not record the public declaration of %s@%s; it claims nothing",
          applicationName,
          version);
    }
  }

  public static List<String> prefixesOf(PdPublicDeclaration declaration) {
    return claimsOf(declaration).stream().map(PublicDeclarationParser.Claim::prefix).toList();
  }

  /**
   * The stored claims. A claim with no cookies is stored as its prefix alone, a string, which is
   * also how every row from before cookies (qits-3523) reads; one with cookies as {@code {"prefix":
   * …, "cookies": […]}}.
   */
  public static List<PublicDeclarationParser.Claim> claimsOf(PdPublicDeclaration declaration) {
    if (declaration.claims == null || declaration.claims.isBlank()) {
      return List.of();
    }
    try {
      List<PublicDeclarationParser.Claim> claims = new ArrayList<>();
      for (JsonNode entry : JSON.readTree(declaration.claims)) {
        if (entry.isTextual()) {
          claims.add(new PublicDeclarationParser.Claim(entry.asText(), List.of()));
        } else {
          List<String> cookies = new ArrayList<>();
          entry.path("cookies").forEach(name -> cookies.add(name.asText()));
          claims.add(new PublicDeclarationParser.Claim(entry.path("prefix").asText(), cookies));
        }
      }
      return List.copyOf(claims);
    } catch (JsonProcessingException e) {
      LOG.warnf("The stored public claims of %s are unreadable: %s", declaration.id, e.getMessage());
      return List.of();
    }
  }

  /** {@link #claimsOf}' form, as JSON. */
  static String storedForm(List<PublicDeclarationParser.Claim> claims) {
    List<Object> entries = new ArrayList<>();
    for (PublicDeclarationParser.Claim claim : claims) {
      if (claim.cookies().isEmpty()) {
        entries.add(claim.prefix());
      } else {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("prefix", claim.prefix());
        entry.put("cookies", claim.cookies());
        entries.add(entry);
      }
    }
    try {
      return JSON.writeValueAsString(entries);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("could not write the public claims", e);
    }
  }

  private boolean exists(String applicationName, String version) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                PdPublicDeclaration.findById(PdPublicDeclaration.idOf(applicationName, version))
                    != null);
  }

  private void store(
      String applicationName,
      String version,
      List<PublicDeclarationParser.Claim> claims,
      String refused) {
    String json = claims == null ? null : storedForm(claims);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              String id = PdPublicDeclaration.idOf(applicationName, version);
              PdPublicDeclaration row = PdPublicDeclaration.findById(id);
              boolean fresh = row == null;
              if (fresh) {
                row = new PdPublicDeclaration();
                row.id = id;
                row.applicationName = applicationName;
                row.version = version;
              }
              row.claims = json;
              row.refused = refused;
              row.readAt = Instant.now();
              if (fresh) {
                row.persist();
              }
            });
  }
}
