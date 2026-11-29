# Third-party components

Jenkins AI Gateway is under the [MIT license](LICENSE). It uses the components below, each under its own license.
Versions are those resolved by the build (`./gradlew dependencies`); the jars in the image carry their own license
files. "Shipped" means inside the application jar and container image.

| Component | Version | License | Where |
| --- | --- | --- | --- |
| Spring Boot, Spring Framework, Spring Security (starters and modules) | 4.1.2 / 7.0.10 / 7.1.2 | Apache-2.0 | shipped |
| Apache Tomcat embed (core, EL, websocket) | 11.0.27 | Apache-2.0 | shipped |
| Jackson (`tools.jackson` 3.x, `jackson-annotations` 2.x) | 3.1.7 / 2.21 | Apache-2.0 | shipped |
| Thymeleaf, thymeleaf-spring6 | 3.1.5.RELEASE | Apache-2.0 | shipped |
| AttoParser, Unbescape | 2.0.7.RELEASE, 1.1.6.RELEASE | Apache-2.0 | shipped |
| Bouncy Castle `bcprov-jdk18on` | 1.87 | Bouncy Castle License (MIT-style) | shipped |
| sqlite-jdbc | 3.54.1.0 | Apache-2.0; its jar also carries a BSD-style notice for included code | shipped |
| htmx (webjar `htmx.org`) | 2.0.11 | 0BSD | shipped |
| Bootstrap (webjar) | 5.3.9 | MIT | shipped |
| webjars-locator-lite | 1.1.5 | MIT | shipped |
| Logback | 1.5.38 | EPL-2.0 or LGPL-2.1-only (dual) | shipped |
| SLF4J (`slf4j-api`, `jul-to-slf4j`) | 2.0.x | MIT | shipped |
| Log4j API and `log4j-to-slf4j` | 2.25.5 | Apache-2.0 | shipped |
| SnakeYAML, Micrometer, JSpecify, Commons Logging | 2.6, 1.17.x, 1.0.x, 1.3.x | Apache-2.0 | shipped |
| Jakarta Annotations API | 3.0.0 | EPL-2.0 or GPL-2.0 with Classpath Exception (dual) | shipped |
| JUnit (Jupiter, Platform), Spring Boot test starters | 6.0.3 | EPL-2.0 (JUnit), Apache-2.0 (starters) | tests only |
| AssertJ, ArchUnit | 3.27.7, 1.5.1 | Apache-2.0 | tests only |
| Mockito | 5.23.0 | MIT | tests only |
| Eclipse Temurin (JRE 25, container base image) | 25 | GPL-2.0 with Classpath Exception | image only |

The license of each library was read from its POM or from the license file inside its jar. The Temurin license is
stated as published by the Eclipse Adoptium project.
