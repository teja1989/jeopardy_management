package com.jeopardy.api;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_USE_FIELD_INJECTION;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Architectural fitness guardrails enforced automatically during Maven {@code test}.
 */
class ArchitectureFitnessTest {

    private static JavaClasses importedClasses;

    @BeforeAll
    static void importClasses() {
        importedClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.jeopardy.api");
    }

    @Test
    void noFieldInjectionAllowed() {
        NO_CLASSES_SHOULD_USE_FIELD_INJECTION.check(importedClasses);
        fields().should().notBeAnnotatedWith(Autowired.class).check(importedClasses);
    }

    @Test
    void noStandardStreamPrintingInProductionCode() {
        NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS.check(importedClasses);
    }

    @Test
    void controllersShouldNotAccessJdbcDirectly() {
        noClasses()
                .that().haveSimpleNameEndingWith("Controller")
                .should().dependOnClassesThat()
                .resideInAnyPackage("org.springframework.jdbc..", "java.sql..")
                .check(importedClasses);
    }

    @Test
    void servicesShouldNotDependOnHttpServletsExceptAuthOrControllers() {
        noClasses()
                .that().haveSimpleNameEndingWith("Service")
                .and().resideOutsideOfPackage("..auth..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("jakarta.servlet..")
                .check(importedClasses);
    }
}
