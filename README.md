<P align="center"><IMG height="150px" src="docs/documentation/tilda-logo.gif">\&nbsp;\&nbsp;\&nbsp;\&nbsp;<IMG height="150px" src="docs/documentation/tilda.gif"></P>



\# TILDA



\*\*Model your data once. Build, evolve, and explore entire data platforms.\*\*



TILDA (\*Transparent Iterative Light Data Architecture\*) is a \*\*model-first framework for data-intensive applications\*\*. Define your data structures and higher-level data patterns in readable JSON; let TILDA turn those definitions into database assets, migrations, Java APIs, and reusable analytics building blocks.



It goes beyond a traditional ORM. TILDA starts at the \*\*data model\*\*, not at an object mapping layer: schemas, relationships, views, history, datamarts, formulas, pivots, and search capabilities are first-class parts of the design. It helps teams build transactional products, analytical systems, and research platforms without hand-maintaining the same design across SQL scripts, application code, and documentation.



```mermaid

\---

config:

&#x20; theme: base

&#x20; flowchart:

&#x20;   nodeSpacing: 30

&#x20;   rankSpacing: 42

&#x20;   wrappingWidth: 240

&#x20;   markdownAutoWrap: false

&#x20;   curve: linear

\---

flowchart TB

&#x20;   M\["🧩 TILDA JSON Model<br/>Structure · Behavior · Analytics"]

&#x20;   G\["Validate \& Generate"]



&#x20;   M --> G

&#x20;   G --> D\["Database Schemas<br/>\& Model-Aware Migrations"]

&#x20;   G --> J\["Typed Java APIs<br/>\& Compile-Time Checks"]

&#x20;   G --> A\["Views · Datamarts<br/>Formulas · Pivots"]

&#x20;   G --> E\["Documentation<br/>CSV · JSON Exports"]



&#x20;   D --> P\[(PostgreSQL)]

&#x20;   D --> S\[(SQL Server)]

&#x20;   D --> B\[(BigQuery)]



&#x20;   classDef core fill:#24638e,color:#ffffff,stroke:#6bb6da,stroke-width:2px;

&#x20;   classDef branch fill:#eaf3f9,color:#163a56,stroke:#9dc3de,stroke-width:1px;

&#x20;   classDef db fill:#e5f5eb,color:#15543a,stroke:#87c7a5,stroke-width:1px;

&#x20;   class M core;

&#x20;   class G,D,J,A,E branch;

&#x20;   class P,S,B db;

```



\### Why TILDA?



\- \*\*Design first, generate the repetitive work.\*\* A schema definition drives database objects, Java access code, and model documentation.

\- \*\*Evolve without migration-script sprawl.\*\* Model-aware migration tooling helps manage changes, including nontrivial schema and data patterns.

\- \*\*Catch model drift earlier.\*\* Generated Java interfaces bring database structure into compile-time checks instead of leaving every mismatch for runtime.

\- \*\*Make analytics part of the model.\*\* Describe derived views, aggregations, pivots, time-oriented structures, formulas, and reusable datamarts alongside operational tables.

\- \*\*Be transparent, not magical.\*\* Generated artifacts are inspectable, and the database remains an explicit part of your architecture.

\- \*\*Grow across database workloads.\*\* The evolving v2.7 branch targets PostgreSQL, SQL Server, and BigQuery, with capabilities varying by backend and feature.



\*\*One framework, many kinds of systems:\*\* OLTP applications, data warehouses and marts, research repositories, reporting platforms, and hybrid operational/analytical products.



\[Continue...](Tilda/README.md)

