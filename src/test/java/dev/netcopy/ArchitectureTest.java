package dev.netcopy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Enforces the no-delete/no-move security invariant of NetCopy.
 *
 * <p>The product code must never call any file-mutating API that could destroy or relocate user
 * files. The only legitimate use of {@code Files.move(... ATOMIC_MOVE)} lives inside
 * {@code dev.netcopy.fs.SafeFileOps} and {@code dev.netcopy.transfer.FileFinalizer}, where it is
 * explicitly whitelisted (see plan: <em>Безопасность как код</em>). Any other usage is a security
 * regression and must be caught by this test.
 *
 * <p>Concrete rules are added in T1.1; this stub keeps the test class wired into surefire so the
 * gate exists from day one.
 */
class ArchitectureTest {

    private static final JavaClasses PRODUCTION_CLASSES = new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages("dev.netcopy");

    /**
     * Sanity check: production code does not depend on JUnit. Acts as a smoke test that
     * ArchUnit imports work; full delete/move rules are added in T1.1.
     */
    @Test
    void productionCodeDoesNotDependOnJUnit() {
        ArchRule rule = noClasses()
            .should().dependOnClassesThat().resideInAPackage("org.junit..");
        rule.check(PRODUCTION_CLASSES);
    }
}
