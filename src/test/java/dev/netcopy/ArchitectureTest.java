package dev.netcopy;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Set;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Enforces the no-delete/no-move security invariant of NetCopy.
 *
 * <p>The product code must never call any file-mutating API that could destroy or relocate user
 * files. The only legitimate uses of {@link Files#move(java.nio.file.Path, java.nio.file.Path,
 * java.nio.file.CopyOption...)}, {@link StandardCopyOption#REPLACE_EXISTING}, deletion APIs and
 * {@link RandomAccessFile#setLength(long)} live inside the explicitly whitelisted classes (see
 * {@link #FILE_MUTATION_WHITELIST}).
 *
 * <p>Whitelist members may not yet exist — that is OK, ArchUnit only checks the imported classes.
 */
class ArchitectureTest {

    /**
     * Fully qualified names of classes allowed to call the otherwise forbidden file-mutation APIs.
     * Membership here is reviewed manually as part of the security model.
     */
    private static final Set<String> FILE_MUTATION_WHITELIST = Set.of(
        "dev.netcopy.fs.SafeFileOps",
        "dev.netcopy.transfer.FileFinalizer",
        "dev.netcopy.state.JsonJobStore",
        // Sidecar pre-allocation only ever GROWS files via RandomAccessFile.setLength —
        // never shrinks. Whitelisted in v0.4.0 once the underlying ArchUnit build was fixed
        // (1.4.0 added Java 25 class-file v69 support; pre-1.4 silently dropped every
        // production class and the rule passed against an empty set).
        "dev.netcopy.state.FileSidecarStore"
    );

    private static final JavaClasses PRODUCTION_CLASSES = new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages("dev.netcopy");

    /**
     * Sanity check: ArchUnit actually imported production classes. Without this guard, a
     * future bytecode-version bump that outpaces ArchUnit (as happened with JDK 25 + ArchUnit
     * 1.3.0 in v0.3.x) silently turns every other rule in this file into a no-op — the rules
     * iterate an empty class set and pass trivially. The threshold is intentionally well above
     * the current ~120 production classes so a partial-import regression also trips it.
     */
    @Test
    void archUnitImportedProductionClasses() {
        int n = PRODUCTION_CLASSES.size();
        assertTrue(n >= 50,
            "ArchUnit imported only " + n + " classes from dev.netcopy. The rules below "
                + "iterate this set; if it is near-empty they all pass trivially. This usually "
                + "means ArchUnit cannot read the JDK's class-file format — bump archunit.version.");
    }

    /**
     * Sanity check: production code does not depend on JUnit. Acts as a smoke test that
     * ArchUnit imports work.
     */
    @Test
    void productionCodeDoesNotDependOnJUnit() {
        ArchRule rule = noClasses()
            .should().dependOnClassesThat().resideInAPackage("org.junit..");
        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void noClassDeletesFiles() {
        ArchRule rule = noClasses()
            .that(notInWhitelist())
            .should(callAnyMethodNamed(Files.class, "delete"))
            .orShould(callAnyMethodNamed(Files.class, "deleteIfExists"))
            .orShould(callAnyMethodNamed(File.class, "delete"))
            .orShould(callAnyMethodNamed(File.class, "deleteOnExit"))
            .because("file deletion is forbidden outside the SafeFileOps whitelist; "
                + "see plan: 'Безопасность как код'");
        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    void noClassMovesFilesOutsideWhitelist() {
        ArchRule rule = noClasses()
            .that(notInWhitelist())
            .should(callAnyMethodNamed(Files.class, "move"))
            .because("Files.move is only allowed inside SafeFileOps / FileFinalizer / JsonJobStore");
        rule.check(PRODUCTION_CLASSES);
    }

    /**
     * {@link Files#copy} can take {@link StandardCopyOption#REPLACE_EXISTING}, which silently
     * destroys the destination. Detecting the option statically is impossible (it is a vararg
     * runtime value), so we ban any reference to the {@code REPLACE_EXISTING} field outside the
     * whitelist. This is strictly stronger than the contract (which only forbids
     * {@code Files.copy + REPLACE_EXISTING}) and therefore safe.
     */
    @Test
    void noClassUsesReplaceExistingOutsideWhitelist() {
        ArchRule rule = noClasses()
            .that(notInWhitelist())
            .should(accessField(StandardCopyOption.class, "REPLACE_EXISTING"))
            .because("REPLACE_EXISTING destroys data; only whitelisted classes may use it");
        rule.check(PRODUCTION_CLASSES);
    }

    /**
     * {@link RandomAccessFile#setLength(long)} can shrink a file as well as grow it. Static
     * analysis cannot tell which direction the call goes, so we forbid every call outside the
     * whitelist (the only legitimate caller is {@code SafeFileOps#openWritePartial}, which uses
     * it strictly for growth).
     */
    @Test
    void noClassCallsRandomAccessFileSetLengthOutsideWhitelist() {
        ArchRule rule = noClasses()
            .that(notInWhitelist())
            .should(callAnyMethodNamed(RandomAccessFile.class, "setLength"))
            .because("RandomAccessFile.setLength can shrink files; allowed only in SafeFileOps");
        rule.check(PRODUCTION_CLASSES);
    }

    /**
     * {@link FileChannel#truncate(long)} is the NIO twin of {@code RandomAccessFile.setLength}
     * — it shrinks any open writable channel. Identical hazard. Banned outside the whitelist
     * to prevent a regression that bypasses the previous rule by using the NIO API.
     */
    @Test
    void noClassCallsFileChannelTruncateOutsideWhitelist() {
        ArchRule rule = noClasses()
            .that(notInWhitelist())
            .should(callAnyMethodNamed(FileChannel.class, "truncate"))
            .because("FileChannel.truncate can shrink files; only the whitelist may use it");
        rule.check(PRODUCTION_CLASSES);
    }

    /**
     * {@link StandardOpenOption#TRUNCATE_EXISTING} silently zeroes the target before writing.
     * Used legitimately by {@code JsonJobStore.writeAtomic} on its tmp file (whitelisted).
     * Forbidden everywhere else so a regression cannot zero a partial / hashes / bitmap or
     * (worse) a final user file.
     */
    @Test
    void noClassUsesTruncateExistingOutsideWhitelist() {
        ArchRule rule = noClasses()
            .that(notInWhitelist())
            .should(accessField(StandardOpenOption.class, "TRUNCATE_EXISTING"))
            .because("TRUNCATE_EXISTING zeroes the target; only the whitelist may use it");
        rule.check(PRODUCTION_CLASSES);
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private static com.tngtech.archunit.base.DescribedPredicate<JavaClass> notInWhitelist() {
        return new com.tngtech.archunit.base.DescribedPredicate<>("not in file-mutation whitelist") {
            @Override
            public boolean test(JavaClass javaClass) {
                String name = javaClass.getFullName();
                // Exclude the whitelist member and any inner classes of it.
                for (String allowed : FILE_MUTATION_WHITELIST) {
                    if (name.equals(allowed) || name.startsWith(allowed + "$")) {
                        return false;
                    }
                }
                return true;
            }
        };
    }

    private static ArchCondition<JavaClass> callAnyMethodNamed(Class<?> owner, String methodName) {
        String description = "call any overload of " + owner.getName() + "." + methodName;
        return new ArchCondition<>(description) {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                item.getMethodCallsFromSelf().forEach(call -> {
                    if (call.getTargetOwner().getFullName().equals(owner.getName())
                        && call.getTarget().getName().equals(methodName)) {
                        events.add(SimpleConditionEvent.violated(call,
                            item.getFullName() + " calls " + owner.getName() + "." + methodName
                                + " at " + call.getSourceCodeLocation()));
                    }
                });
            }
        };
    }

    private static ArchCondition<JavaClass> accessField(Class<?> owner, String fieldName) {
        String description = "access field " + owner.getName() + "." + fieldName;
        return new ArchCondition<>(description) {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                for (JavaFieldAccess access : item.getFieldAccessesFromSelf()) {
                    if (access.getTargetOwner().getFullName().equals(owner.getName())
                        && access.getTarget().getName().equals(fieldName)) {
                        events.add(SimpleConditionEvent.violated(access,
                            item.getFullName() + " accesses " + owner.getName() + "." + fieldName
                                + " at " + access.getSourceCodeLocation()));
                    }
                }
            }
        };
    }

}
