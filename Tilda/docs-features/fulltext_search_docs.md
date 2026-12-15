## Full-Text Indexes

A full-text index is declared in a table object's ordinary `indices` array. Its `columns` list identifies the text to search, and its `fulltext` field supplies database-specific settings.

For PostgreSQL, Tilda creates a hidden, stored `tsvector` column and a GIN index on that column. It also generates a factory lookup that searches the index and returns matching records ranked by relevance.

```json
{
  "indices": [
    {
      "name": "DocumentSearch",
      "columns": ["documentTitle", "documentDescription"],
      "db": true,
      "fulltext": {
        "details": [
          {
            "db": "postgres",
            "tsvectorColumn": "search_tsv",
            "configuration": "english"
          }
        ]
      }
    }
  ]
}
```

The example assumes `documentTitle` and `documentDescription` are scalar STRING columns on the same object. Tilda concatenates their values in the declared order, separated by spaces, and treats NULL values as empty strings. The generated `search_tsv` column is a database artifact, not an application-visible or writable Tilda column.

### Database Selection

Each `fulltext.details` entry selects a database backend and its settings. Currently, only one entry is supported, and its `db` must be exactly `postgres`.

:balloon: **NOTE**: Full-text indexes require PostgreSQL 15 or later. BigQuery full-text indexes are **not implemented**. A table may target both PostgreSQL and BigQuery, but this index and its generated column are created only on PostgreSQL.

### Full-Text Index Fields

The index-level fields are:

- `name` (required): The logical index name. Tilda derives the physical index name from the object and index names.
- `columns` (required): One or more distinct, non-calculated scalar STRING columns from the same object. Use plain column names without index modifiers. Their order determines the order in which the source text is combined; it does not assign individual column weights.
- `db` (default `true`): Must be `true`. Application-only full-text indexes are not supported.
- `fulltext` (required): The full-text index settings object.

The `fulltext` object contains:

- `details` (required): A non-empty array of backend-specific settings. Currently it must contain one PostgreSQL entry; wildcard, alias, duplicate, and other backend entries are not supported.

Each `fulltext.details` entry contains:

- `db` (required): Must be exactly `postgres`.
- `tsvectorColumn` (required): Name of the hidden generated PostgreSQL column. It must be a valid identifier within database length limits and must not collide with a model column or another full-text artifact on the table.
- `configuration` (default `english`): A PostgreSQL text-search configuration available on the target database, such as `english` or `simple`. A schema-qualified name is also supported.

For example, to use PostgreSQL's `simple` configuration:

```json
{
  "name": "CodeSearch",
  "columns": ["code", "description"],
  "fulltext": {
    "details": [
      {
        "db": "postgres",
        "tsvectorColumn": "code_search_tsv",
        "configuration": "simple"
      }
    ]
  }
}
```

A full-text index is non-unique and cannot also be a vector, clustered, ordered, or partial index. Do not specify `vector`, `orderBy`, `subWhere`, `subQuery`, `cluster: true`, or `nullsNotDistinct: true`. Full-text indexes must be declared directly on a table; they are not supported through `indexTemplates`.

### Generated Lookup

For the `DocumentSearch` example, Tilda generates a factory method of the form:

```java
ListResults<Document_Data> results =
    Document_Factory.lookupWhereDocumentSearch(connection, "\"kidney disease\" -pediatric", 25);
```

The method accepts a PostgreSQL connection, a non-null search string, and a maximum result count. `maxCount` must be nonnegative and less than `Integer.MAX_VALUE`. The search string is bound as a prepared-statement parameter.

The lookup uses PostgreSQL's `websearch_to_tsquery` with the configured text-search configuration and orders matches by descending `ts_rank`. The generated `tsvector` and rank are not exposed as model fields. Calling the lookup with a non-PostgreSQL connection throws `UnsupportedOperationException`.

:balloon: **NOTE**: Full-text search markers on view queries currently encounter a proxy-validation limitation and are not usable end to end. The lookup above is for a direct table index.

### Migration Considerations

Tilda creates the generated column and GIN index when needed. Changes to the source columns or text-search configuration can require rebuilding them. Adding or rebuilding a stored generated column and index on a populated table can involve significant backfill, storage, and locking costs.

Removing the index declaration does not automatically remove an existing full-text index or generated column.

PostgreSQL references: [Text Search Configuration](https://www.postgresql.org/docs/15/textsearch-configuration.html) and [Parsing Queries](https://www.postgresql.org/docs/15/textsearch-controls.html#TEXTSEARCH-PARSING-QUERIES).