// Build-only: spring-boot-gradle-plugin 4.0.10 (bootBuildImage) pulls vulnerable httpclient5/httpcore5/commons-lang3
// (GHSA-hjcp-jmpx-g3qm, hf6x-8p5f-cgmf, v3jc-474w-2wm6, j288-q9x7-2f5v). Remove once the plugin ships fixed versions.
buildscript {
	dependencies {
		constraints {
			classpath("org.apache.httpcomponents.client5:httpclient5:5.6.6")
			classpath("org.apache.httpcomponents.core5:httpcore5:5.4.4")
			classpath("org.apache.httpcomponents.core5:httpcore5-h2:5.4.4")
			classpath("org.apache.commons:commons-lang3:3.22.0")
		}
	}
}

plugins {
	kotlin("jvm") version "2.4.21"
	kotlin("plugin.spring") version "2.4.21"
	id("org.springframework.boot") version "4.0.10"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "com.chico"
version = "2.0.0"
description = "extação agrodog"


java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

repositories {
	mavenCentral()
	// jasperreports-pdf 7.0.7+ depends on Jaspersoft's own openpdf build, which is not on Maven Central.
	exclusiveContent {
		forRepository { maven("https://jaspersoft.jfrog.io/jaspersoft/third-party-ce-artifacts/") }
		filter { includeVersionByRegex("com.github.librepdf", ".*", ".*jaspersoft.*") }
	}
}

// Spring Boot 4.0.10 traz Tomcat 11.0.27 (GHSA-hjgg-fgrg-v37h, critica). Remover quando o Boot trouxer 11.0.29+.
extra["tomcat.version"] = "11.0.29"

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("org.springframework.boot:spring-boot-starter-webflux")
	implementation("org.springframework.boot:spring-boot-starter-webclient")
	implementation("org.springframework.boot:spring-boot-starter-mail")
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-quartz")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.springframework.security:spring-security-oauth2-jose")
	implementation("org.apache.poi:poi-ooxml:5.4.1")
	implementation("io.jsonwebtoken:jjwt-api:0.12.6")
	implementation("net.sf.jasperreports:jasperreports:7.0.7")
	implementation("net.sf.jasperreports:jasperreports-pdf:7.0.7")
	implementation("net.sf.jasperreports:jasperreports-jdt:7.0.7")
	implementation("net.sf.jasperreports:jasperreports-fonts:7.0.7")
	implementation("net.sf.jasperreports:jasperreports-charts:7.0.7")
	implementation("org.eclipse.jdt:ecj:3.38.0")
	implementation("tools.jackson.module:jackson-module-kotlin")
	implementation("io.projectreactor.kotlin:reactor-kotlin-extensions")
	implementation("org.jetbrains.kotlin:kotlin-reflect")
	implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
	implementation("io.modelcontextprotocol.sdk:mcp-core:2.2.1")
	implementation("io.modelcontextprotocol.sdk:mcp-json-jackson3:2.2.1")
	runtimeOnly("io.jsonwebtoken:jjwt-impl:0.12.6")
	runtimeOnly("io.jsonwebtoken:jjwt-jackson:0.12.6")
	runtimeOnly("org.postgresql:postgresql")
	runtimeOnly("com.sap.cloud.db.jdbc:ngdbc:2.22.11")
	testImplementation("org.springframework.boot:spring-boot-starter-test")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testImplementation("org.springframework.boot:spring-boot-starter-security-test")
	testImplementation("io.projectreactor:reactor-test")
	testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
	testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
	compilerOptions {
		freeCompilerArgs.addAll("-Xjsr305=strict")
	}
}

tasks.withType<Test> {
	useJUnitPlatform()
}
