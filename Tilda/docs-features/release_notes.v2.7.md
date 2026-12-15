# Tilda v2.7

Tilda v2.7 is amajor release that extends schema management across database backends, updates index
definitions, and adds new migration and JSON capabilities. This release also includes tooling, utility, and 
reliability improvements.

Major new features are:
- BigQuery support for table definitions, vector indices, and migration
- Expanded index definition to include Vector and FullText capabilities
- Tilda DSL JSON Schema and Agentic best practices.

# New Notable Features

## Database Compatibility and BigQuery

Tilda schemas can now declare which objects and views target each database. PostgreSQL remains the inherited default; application schemas can add BigQuery or make selected entities exclusive to it. Generation and migration use these declarations together with the configured connections to determine which database artifacts to manage.

```json
{
  "dbCompatibility": {
    "targets": [
      { "db": "bigquery", "objects": ["*"], "views": ["*"] },
      { "db": "bigquery", "only": true, "objects": ["CohortMart*"], "views": ["Monthly*"] }
    ]
  }
}
```

In this example, objects and views target both PostgreSQL and BigQuery, except those matched by the exclusive route, which target BigQuery only. Foreign-key enforcement exceptions can preserve a logical relationship when its destination is not present on a particular backend.

BigQuery schema generation and migration now include backend-aware metadata and DDL handling,
as well as vector-index support. Changes to table and column descriptions are batched into a single 
table-metadata update, preserving other metadata. Migration also correctly clears and verifies BigQuery 
table clustering.

:balloon: **NOTE**: Migration reports unsupported attempts to add a required column or change a nullable column to 
required on an existing BigQuery table, rather than issuing an unsupported alteration.

:balloon: **NOTE**: This is an initial implementation: BigQuery primary/foreign-key 
migration and broader integration verification remain outstanding, and this work does not yet 
provide generated-object BigQuery runtime reads or writes.

:balloon: **NOTE**: On the Java side, `BQHelper` can optionally collect billed bytes for query jobs 
in a shared tracker, including failed attempts. Unavailable statistics make the total incomplete, 
and script child jobs are not counted separately from their parent. The helper also resolves a 
native BigQuery client from a Tilda connection.

- [BQ Enablement #900](https://github.com/CapsicoHealth/Tilda/issues/900)
- [dbCompatibility to generalize multi-database support #906](https://github.com/CapsicoHealth/Tilda/issues/906)
- [BigQuery cost tracking #909](https://github.com/CapsicoHealth/Tilda/issues/909)
- [BigQuery migration improvements #911](https://github.com/CapsicoHealth/Tilda/issues/911)
- [BigQuery and storage helpers #909](https://github.com/CapsicoHealth/Tilda/issues/909)



## Vector Index Definitions

Vector indexes now have shared distance settings and backend-specific details, allowing PostgreSQL and BigQuery to use different algorithms and options for the same modeled index:

```json
{
  "name": "EmbeddingByCosine",
  "columns": ["embedding"],
  "vector": {
    "distance": "cosine",
    "details": [
      { "db": "postgres", "algorithm": "hnsw", "options": [
        { "option": "m", "value": "16" },
        { "option": "ef_construction", "value": "200" }
      ] },
      { "db": "bigquery", "algorithm": "tree_ah", "options": [
        { "option": "leaf_node_embedding_count", "value": "500" }
      ] }
    ]
  }
}
```

**Breaking change:** The old PostgreSQL vector column-modifier syntax, such as `embedding (type=ivfflat; operator=vector_l2_ops;)`, must be converted to the `vector` object. A physical vector index needs a matching detail for each database targeted by its table, or a single wildcard detail where the settings are valid for all targets.

- [Generalize specialty index definitions for vectors #904](https://github.com/CapsicoHealth/Tilda/issues/904)
- [Documentation](https://github.com/CapsicoHealth/Tilda/wiki/Tilda-JSON-Syntax%3A-Object-Indices#vector-indexes)


## PostgreSQL full-text search

Up until now, you could create full-text indices on tables managed by Tilda, but it all had to be done manually and could get quite cumbersome: you couldn't really manage migration, or changes.

Now, you can declare a `fulltext` index over scalar string columns. Tilda manages a hidden stored `tsvector` column and GIN index, and generates ranked factory lookups using PostgreSQL text-search configurations. Migration detects changes to the index definition and can rebuild its artifacts; adding or rebuilding them on populated tables has storage and locking costs. PostgreSQL 15+ only.

  For example, an index on a document object's `documentTitle` and `documentDescr` columns:

  ```json
     { "name":"DocLib_Doc"
      ,"description":"Blah..."
      ,"columns":[
          { "name":"documentUrl"  , "type":"STRING( 4096)", "nullable":false, "description":"Blah." }
         ,{ "name":"documentTitle", "type":"STRING( 4096)", "nullable":true , "description":"Blah." }
         ,{ "name":"documentDescr", "type":"STRING(32000)", "nullable":true , "description":"Blah." }
        ]
      ,"primary": { "autogen": true, "sequence": true, "keyBatch": 100 }
      ,"indices":[
           { "name":"DocumentUrl"    , "columns":["documentUrl"  ], "orderBy":[] }
          ,{ "name":"DocumentTitle"  , "columns":["documentTitle"], "orderBy":["documentUrl"] }
          ,{ "name": "DocumentSearch", "columns": ["documentTitle", "documentDescription"]
                                     , "fulltext": {
                                          "details":[ { "db"            : "postgres"
                                                       ,"tsvectorColumn": "search_tsv"
                                                       ,"configuration" : "english"
                                                      }
                                                    ]
                                        }
           }
        ]
     }
  ```

View queries can reference a source table's full-text or vector index and generate ranked or 
nearest-neighbor lookups. The view must project a complete primary or database-guaranteed unique key from the source table; pivot and cascaded-view sources are not supported. Currently PostgreSQL only. [#517](https://github.com/CapsicoHealth/Tilda/issues/517)

- [FullText indexing capabilities #517](https://github.com/CapsicoHealth/Tilda/issues/517)
- [Documentation](https://github.com/CapsicoHealth/Tilda/wiki/Tilda-JSON-Syntax:-Object-Indices#fulltext-indexes)

## Migration Enhancements

Migration definitions can move tables and views between database schemas and can combine a move with a rename. In the destination schema's definition, the `schema` in a `moves` entry identifies the source schema:

```json
{
  "migrations": {
    "moves": [
      { "schema": "LEGACY", "objects": ["Document"], "views": ["DocumentSummary"] }
    ],
    "renames": [
      { "object": "Document", "column": "title", "oldNames": ["documentTitle"] }
    ]
  }
}
```

Extra DDL can also be selected per database backend. For example, the following resources run only for their named database:

```json
{
  "extraDDL": {
    "after": [
      "_tilda.Documents.postgres.search.sql",
      "_tilda.Documents.bigquery.search.sql"
    ]
  }
}
```

- [Move tables/views across schemas and rename them #886](https://github.com/CapsicoHealth/Tilda/issues/886)
- [Run extra DDL per database backend #905](https://github.com/CapsicoHealth/Tilda/issues/905)

## Recursive JSON Schemas

JSON schema definitions can refer back to a previously defined JSON type, including recursively, and can resolve supported references outside the current schema. This allows tree-like structures to be modeled without repeatedly defining the same fields:

```json
{
  "name": "tree",
  "type": "JSON",
  "description": "A tree of nodes",
  "jsonSchema": {
    "typeName": "Tree",
    "description": "A tree with a root node",
    "fields": [
      {
        "name": "root", "type": "JSON", "description": "Root node",
        "jsonSchema": {
          "typeName": "TreeNode",
          "description": "A node and its children",
          "fields": [
            { "name": "label", "type": "STRING", "description": "Node label" },
            { "name": "children", "type": "JSON[]", "description": "Child nodes",
              "jsonSchema": { "typeName": "TreeNode" } }
          ]
        }
      }
    ]
  }
}
```

- [Recursive JSON references #887](https://github.com/CapsicoHealth/Tilda/issues/887)

## Agentic Enablement

Tilda's power resides in its formal data model definition capabilities, across Java, JSON, CSV
and SQL, and across multiple databases. This has proven to be a perfect fit for agentic-driven 
development. In this release, we now have a full JSON DSL definition, and starting an official
"best practices" markdown file, for direct agentic consumption.

- [Tilda DSL schema definition #898](https://github.com/CapsicoHealth/Tilda/issues/898)
- [Agent guidance #912](https://github.com/CapsicoHealth/Tilda/issues/912)

#### JSON DSL
Tilda provides a JSON Schema for its own schema-definition language, making the structure available to JSON-aware editors and tools. The generator can produce a schema file from the current Tilda model:

```text
java -cp "<Tilda and dependency classpath>" tilda.GenTildaJsonSchema tilda.schema.json
```

JSON Schema validation complements Tilda's parser; cross-references and other semantic rules still require Tilda validation.

#### Tilda agentic best practices

Added Tilda best-practices guidance in `/Tilda/BEST_PRACTICES.TILDA.md`.


<BR>
<BR>


# Other Enhancements, Updates and Bug Fixes

## System Updates

- Dependency library updates. [#901](https://github.com/CapsicoHealth/Tilda/issues/901)
- Hardened `LogUtil` behavior. [#908](https://github.com/CapsicoHealth/Tilda/issues/908)
- Initialization failures now terminate the process instead of leaving Tilda partially initialized. [#896](https://github.com/CapsicoHealth/Tilda/issues/896)
- Build modernization blueprint covering a containerized development database and Gradle-based workflows. This is a plan, not a claim that the proposed build has been implemented. [#897](https://github.com/CapsicoHealth/Tilda/issues/897)

## Other Features

- Skip generation for unchanged schemas while accounting for their dependencies. [#903](https://github.com/CapsicoHealth/Tilda/issues/903)
- Google Cloud Storage support for zonal buckets, including gRPC-based access and signed URLs. [#907](https://github.com/CapsicoHealth/Tilda/issues/907)
- Concurrency utilities, including an executor pool and exception collection. [#899](https://github.com/CapsicoHealth/Tilda/issues/899)
- UUID utility and database-handling enhancements. [#891](https://github.com/CapsicoHealth/Tilda/issues/891)
- Select a named connection for reverse engineering. [#892](https://github.com/CapsicoHealth/Tilda/issues/892)
- BigQuery `safe_LEAST` and `safe_GREATEST` helpers. [#885](https://github.com/CapsicoHealth/Tilda/issues/885)
- File, cloud storage, duration, text, and SmartCopy utility updates. [#889](https://github.com/CapsicoHealth/Tilda/issues/889)
- Upsert support for partial unique indexes. [#888](https://github.com/CapsicoHealth/Tilda/issues/888)
- Connections other than `MAIN` and `KEYS` may use an `initial` pool size of zero or less to skip normal startup initialization while remaining available for migration and explicit access. Migration connections also use a longer default query timeout. [#910](https://github.com/CapsicoHealth/Tilda/issues/910)
- For Postgres/SQLServer, implement an easy way to attempt acquiring a lock at the DB level using [#913](https://github.com/CapsicoHealth/Tilda/issues/913)



## Other Bugs

- Fixed `copyTo` handling of JSON schema variables. [#893](https://github.com/CapsicoHealth/Tilda/issues/893)
- Detect index-name collisions across tables instead of allowing an index creation to fail silently. [#895](https://github.com/CapsicoHealth/Tilda/issues/895)

