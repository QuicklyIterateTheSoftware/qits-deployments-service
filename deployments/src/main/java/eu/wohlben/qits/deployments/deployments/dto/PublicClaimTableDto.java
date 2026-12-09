package eu.wohlben.qits.deployments.deployments.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.deployments.deployments.entity.PdPublicClaimTable;
import java.util.List;

/**
 * {@code GET /deployments/api/public-claims} (qits-3262 C2): which principal may claim which path
 * prefix on qits-public, and the files refused.
 *
 * @param version only goes up; the {@code ETag} is this number
 */
public record PublicClaimTableDto(long version, List<Claim> claims, List<Refused> refused) {

  public PublicClaimTableDto {
    claims = claims == null ? List.of() : List.copyOf(claims);
    refused = refused == null ? List.of() : List.copyOf(refused);
  }

  /**
   * One granted prefix. {@code principal} is {@code application:<application>}. {@code cookies} are
   * the names the service may set under the prefix (qits-3523); left out of the JSON when there are
   * none, as qits-public writes it, so a table without cookies keeps its bytes and its digest.
   */
  public record Claim(
      String principal,
      String application,
      String environment,
      String deployedVersion,
      String prefix,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> cookies) {

    public Claim {
      cookies = cookies == null ? List.of() : List.copyOf(cookies);
    }

    public Claim(
        String principal,
        String application,
        String environment,
        String deployedVersion,
        String prefix) {
      this(principal, application, environment, deployedVersion, prefix, List.of());
    }
  }

  /** One refused file: none of its prefixes is granted, and the deployment goes on. */
  public record Refused(
      String principal,
      String application,
      String environment,
      String deployedVersion,
      String reason) {}

  public static PublicClaimTableDto of(PdPublicClaimTable row, ObjectMapper json) {
    try {
      return json.readValue(row.body, PublicClaimTableDto.class);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(
          "the stored public claim table is unreadable: " + e.getMessage(), e);
    }
  }
}
