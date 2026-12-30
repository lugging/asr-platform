package com.example.asr.boot;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * Enforces compile-time and architectural boundaries specified in the ASR engineering blueprint:
 * 1. `core` depends on neither Spring, ONNX Runtime, nor any outer module.
 * 2. `application` depends only on `core` + SLF4J/JDK — never ONNX Runtime or Spring.
 * 3. `web` controllers/WebSocket handlers never invoke `paraformer` or `audio` concrete classes directly.
 * 4. `client` SDK depends only on `core` + JDK/Jackson/SLF4J — zero Spring or ONNX Runtime coupling.
 * 5. ONNX Runtime types (`ai.onnxruntime..`) never leak outside `paraformer` or `boot.lifecycle`.
 */
@AnalyzeClasses(
        packages = "com.example.asr",
        importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureBoundaryTest {

    @ArchTest
    static final ArchRule coreShouldBePureDomain = noClasses()
            .that().resideInAPackage("..core..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                    "..application..",
                    "..audio..",
                    "..paraformer..",
                    "..web..",
                    "..client..",
                    "..boot..",
                    "org.springframework..",
                    "ai.onnxruntime..");

    @ArchTest
    static final ArchRule applicationShouldNotDependOnSpringOrOnnxOrAdapters = noClasses()
            .that().resideInAPackage("..application..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                    "..audio..",
                    "..paraformer..",
                    "..web..",
                    "..client..",
                    "..boot..",
                    "org.springframework..",
                    "ai.onnxruntime..");

    @ArchTest
    static final ArchRule webShouldOnlyDependOnApplicationAndCore = noClasses()
            .that().resideInAPackage("..web..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                    "..audio..",
                    "..paraformer..",
                    "..client..",
                    "..boot..",
                    "ai.onnxruntime..");

    @ArchTest
    static final ArchRule audioAdapterShouldNotDependOnOnnxOrSpring = noClasses()
            .that().resideInAPackage("..audio..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                    "..paraformer..",
                    "..web..",
                    "..client..",
                    "..boot..",
                    "org.springframework..",
                    "ai.onnxruntime..");

    @ArchTest
    static final ArchRule paraformerAdapterShouldNotDependOnSpringOrWeb = noClasses()
            .that().resideInAPackage("..paraformer..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                    "..web..",
                    "..client..",
                    "..boot..",
                    "org.springframework..");

    @ArchTest
    static final ArchRule clientSdkShouldBePureJavaWithoutSpringOrOnnx = noClasses()
            .that().resideInAPackage("..client..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                    "..application..",
                    "..audio..",
                    "..paraformer..",
                    "..web..",
                    "..boot..",
                    "org.springframework..",
                    "ai.onnxruntime..");
}
