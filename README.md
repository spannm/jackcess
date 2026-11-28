<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/banner/banner-dark.svg">
    <img src=".github/banner/banner.svg" width="440" alt="Jackcess">
  </picture>
</div>

<p align="center">The Pure Java API for Microsoft Access Databases</p>

<div align="center">
  <a href="https://central.sonatype.com/artifact/io.github.spannm/jackcess"><img src="https://img.shields.io/maven-central/v/io.github.spannm/jackcess?label=Maven%20Central&style=flat-square" alt="Maven Central Version"></a>
  <a href="https://github.com/spannm/jackcess/stargazers"><img src="https://img.shields.io/github/stars/spannm/jackcess?logo=github&label=&logoColor=white&labelColor=555555&color=007ec6&style=flat-square" alt="GitHub Stars"></a>
  <a href="https://github.com/spannm/jackcess/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/spannm/jackcess/ci.yml?label=Build%20(Linux%2FWin%2C%20JDK%208%2F21)&style=flat-square" alt="GitHub Actions Workflow Status"></a>
  <br>
  <a href="https://javadoc.io/doc/io.github.spannm/jackcess"><img src="https://javadoc.io/badge2/io.github.spannm/jackcess/javadoc.svg?style=flat-square" alt="Javadoc"></a>
  <a href="https://apidia.net/mvn/io.github.spannm/jackcess"><img src="https://apidia.net/mvn/io.github.spannm/jackcess/badge_flat_square.svg" alt="APIdia"></a>
</div>

<p style="height: 20px;">&nbsp;</p>

**Jackcess** is an open-source Java library for reading from and writing to Microsoft Access databases (`.mdb` and `.accdb`).

Unlike JDBC-based solutions, Jackcess provides a direct, low-level API to manipulate Access files without the overhead of a database engine. It is the library powering [UCanAccess](https://github.com/spannm/ucanaccess).

Jackcess is not an application. There is no GUI. It's a library, intended for other developers to build Java applications.

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/list-check-dark.svg"><img src=".github/icons/list-check.svg" height="20" alt=""></picture> Key Features

* **Pure Java**: 100% Java implementation. No native dependencies, no DLLs, no MS Access installation required.

* **Wide Version Support**: Supports Access versions 2000, 2003, 2007, 2010, 2013, 2016, and 2019.

* **Read & Write**: Create tables, insert rows, update data, and read complex schemas directly from the file.

* **Schema Manipulation**: Programmatically create or modify table structures, indexes, and relationships.

<p style="height: 20px;">&nbsp;</p>

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/stack-2-dark.svg"><img src=".github/icons/stack-2.svg" height="20" alt=""></picture> Tech Stack & Dependencies

* **Java Version**: 8 or higher. As of 5.2.0 Jackcess runs on Java 8 again (versions 5.0.0 to 5.1.7 required Java 11). LTS versions like Java 17 and 21 are fully supported, the tests run on Java 8 and 21.

* **Optional Dependency**:
  * [Apache POI](https://poi.apache.org/): only needed for compound OLE attachment data; everything else has zero runtime dependencies.

* **Build Tool**: [Maven](https://maven.apache.org/)

* **Code Quality**: Enforced via Checkstyle and PMD.

<p style="height: 20px;">&nbsp;</p>

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/package-dark.svg"><img src=".github/icons/package.svg" height="20" alt=""></picture> Installation

To use Jackcess in your project, add the following dependency.

### Maven (`pom.xml`)

```xml
<dependency>
    <groupId>io.github.spannm</groupId>
    <artifactId>jackcess</artifactId>
    <version>5.2.0</version>
</dependency>
```

### Gradle (Groovy / `build.gradle`)

```groovy
implementation 'io.github.spannm:jackcess:5.2.0'
```

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/rocket-dark.svg"><img src=".github/icons/rocket.svg" height="20" alt=""></picture> Usage Example

Jackcess is a library for developers. Here is a quick look at the API for reading rows:

```java
import io.github.spannm.jackcess.*;

import java.io.File;

try (Database db = DatabaseBuilder.open(new File("database.accdb"))) {
    Table table = db.getTable("friends");
    for (Row row : table) {
        System.out.println("Friend Name: " + row.get("name"));
    }
}

```

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/bolt-dark.svg"><img src=".github/icons/bolt.svg" height="20" alt=""></picture> Performance Tips

Jackcess flushes every write to disk immediately by default (`autoSync=true`), so the database file is left in a consistent state after each call to `addRow`, `updateRow`, or `deleteRow`. This safety comes at a real cost: each of these calls ends with an `fsync`-style flush, which on typical hardware can dominate the call's runtime (roughly two to three orders of magnitude slower than a flush-free write in local benchmarking).

If your workload issues many individual row mutations, consider:

* **Batching writes**: `Table.addRows(List<Object[]>)` wraps the whole batch in a single flush instead of one per row.
* **Disabling auto-sync** for bulk operations, then flushing explicitly once you are done:

  ```java
  try (Database db = DatabaseBuilder.newDatabase(file).withAutoSync(false).create()) {
      Table table = ...;
      for (Object[] row : manyRows) {
          table.addRow(row);
      }
      db.flush(); // flush once, after all writes
  }
  ```

  Note that disabling auto-sync trades write durability for speed: if the JVM crashes before the next flush, recently written data may be lost or the file left in an inconsistent state.

A small [JMH](https://github.com/openjdk/jmh) benchmark suite (`src/jmh`) is included to measure this and other operations; it is not part of the regular build and can be run on demand via `mvn -Pjmh clean package && java -jar target/benchmarks.jar`.

## <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/heart-dark.svg"><img src=".github/icons/heart.svg" height="20" alt=""></picture> Origin & Maintenance

This project is a modern fork of the original [Jackcess project on SourceForge](https://sourceforge.net/projects/jackcess/), created by James Ahlborn.
The fork was created to ensure compatibility with modern Java versions, minimize dependencies and serve as the foundation for [UCanAccess](https://github.com/spannm/ucanaccess).

Beyond tracking the upstream project, this fork also offers:

* Java 8 compatibility (upstream Jackcess 5.x requires Java 11)
* Zero dependencies besides optional Apache POI
* Ships with an **extensive test suite** (2,700+ tests, currently ~91% line coverage)
* Complete Javadoc on the core public API
* Has picked up a number of new smaller fixes since forking

### <picture><source media="(prefers-color-scheme: dark)" srcset=".github/icons/scale-dark.svg"><img src=".github/icons/scale.svg" height="20" alt=""></picture> License

Jackcess is licensed under the **Apache License, Version 2.0**.

<p style="height: 40px;">&nbsp;</p>

<div align="center">
<table style="border-collapse: collapse;">
  <tr>
    <td align="center" style="padding: 40px; border: 2px solid #3a82c2;">
      <picture><img src=".github/icons/star.svg" height="20" alt=""></picture> <picture><img src=".github/icons/star.svg" height="28" alt=""></picture> <picture><img src=".github/icons/star.svg" height="20" alt=""></picture><br><br>
      <strong>Enjoying Jackcess? Please <a href="https://github.com/spannm/jackcess">leave a star</a> to support the project!</strong><br>
      <small>Your stars help others discover the project and keep it maintained.</small>
    </td>
  </tr>
</table>
</div>
