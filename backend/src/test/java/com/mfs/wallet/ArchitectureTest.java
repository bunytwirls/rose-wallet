package com.mfs.wallet;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.mfs.wallet", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {
    @ArchTest
    static final ArchRule ledgerWriterIsInternal = noClasses().that().resideOutsideOfPackage("..wallet.wallet..")
            .should().dependOnClassesThat().haveSimpleName("LedgerWriter");

    @ArchTest
    static final ArchRule loansUsePostingPort = noClasses().that().resideInAPackage("..lending..")
            .should().dependOnClassesThat(DescribedPredicate.<JavaClass>describe("are wallet internals",
                    type -> type.getPackageName().equals("com.mfs.wallet.wallet")
                            && !type.getSimpleName().equals("LoanLedger")));

    @ArchTest
    static final ArchRule identityDoesNotDependOnMoneyModules = noClasses().that().resideInAPackage("..identity..")
            .should().dependOnClassesThat().resideInAnyPackage("..wallet.wallet..", "..lending..");

    @ArchTest
    static final ArchRule notificationDoesNotDependOnPostingModules =
            noClasses().that().resideInAPackage("..notification..")
                    .should().dependOnClassesThat().resideInAnyPackage("..wallet.wallet..", "..lending..");
}
