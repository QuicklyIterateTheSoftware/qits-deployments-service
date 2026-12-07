package eu.wohlben.qits.deployments.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * {@link ApiWireReflection} lists every DTO record and every table {@code Content} record.
 *
 * <p>On a JVM Jackson binds these records whether or not they are registered, so every other test
 * stays green when one is missing. In the native binary the missing record fails at runtime: {@code
 * GET /deployments/api/public-claims} answered 500 on every call in release 2026.1206.234738,
 * because {@code PublicClaimTables.Content} and {@code PublicClaimTableDto} were not listed. The
 * table hash and the stored body are written by a plain {@code ObjectMapper}, which the build step
 * does not see.
 *
 * <p>A closure check, not a count: it fails on the commit that adds a record and forgets it, and
 * names the record.
 */
class ApiWireRegistrationTest {

  private static final List<String> DTO_PACKAGES =
      List.of(
          "eu.wohlben.qits.deployments.deployments.dto",
          "eu.wohlben.qits.deployments.environments.dto");

  /** The table builders whose {@code Content} record is hashed through a plain mapper. */
  private static final String CONTROL_PACKAGE = "eu.wohlben.qits.deployments.deployments.control";

  @Test
  public void everyDtoAndTableContentRecordIsRegisteredForReflection() {
    Set<String> registered = registeredTargets();
    Set<String> missing = new TreeSet<>();
    for (JavaClass candidate : candidates()) {
      if (!registered.contains(candidate.getName())) {
        missing.add(candidate.getName());
      }
    }
    assertEquals(
        Set.of(),
        missing,
        () ->
            "these records are serialised by Jackson but absent from ApiWireReflection; in the"
                + " native binary each fails at runtime: "
                + missing);
  }

  @Test
  public void theCandidatesAreActuallyFound() {
    // Without this, the closure check passes when the scan finds nothing.
    List<String> names = candidates().stream().map(JavaClass::getName).toList();
    assertFalse(names.isEmpty(), "no record found to check");
    assertFalse(
        names.stream().noneMatch(name -> name.endsWith("PublicClaimTables$Content")),
        "PublicClaimTables.Content is not among the candidates: " + names);
  }

  private static List<JavaClass> candidates() {
    List<JavaClass> found = new java.util.ArrayList<>();
    new ClassFileImporter()
        .importPackages(DTO_PACKAGES)
        .stream()
        .filter(JavaClass::isRecord)
        .forEach(found::add);
    new ClassFileImporter()
        .importPackages(CONTROL_PACKAGE)
        .stream()
        .filter(JavaClass::isRecord)
        .filter(candidate -> candidate.getSimpleName().equals("Content"))
        .filter(candidate -> candidate.getName().contains("Tables$"))
        .forEach(found::add);
    return found;
  }

  private static Set<String> registeredTargets() {
    RegisterForReflection annotation =
        ApiWireReflection.class.getAnnotation(RegisterForReflection.class);
    Set<String> names = new TreeSet<>();
    for (Class<?> target : annotation.targets()) {
      names.add(target.getName());
    }
    names.addAll(List.of(annotation.classNames()));
    return names;
  }
}
