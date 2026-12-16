# S3 and object storage sources

A source of the type **S3 / object storage** reads a bucket, including every subfolder, and indexes the files. It works with
AWS S3 and with stores that speak its API, such as MinIO, Ceph, Cloudflare R2 and Google Cloud Storage in interoperability mode.
Azure Blob Storage's own API is not supported.

## Set up

1. **Sources → New source**, type *S3 / object storage*. Enter the bucket and, optionally, a folder (prefix). Leave the endpoint
   blank for AWS; for other stores enter their URL and keep *path-style requests* on.
2. **New ingestion job**. Enter an access key and secret key that may list and read the bucket, or leave both blank for a public
   bucket. The credentials of the ContextCrate server itself are never used.
3. Start the run, or give the job a schedule.

An endpoint in a private network, such as an in-cluster MinIO, is refused unless
`CONTEXTCRATE_CRAWLER_ALLOW_PRIVATE_NETWORKS=true`.

## Which files are read

| Files | Handling |
|---|---|
| Markdown, plain text, source code | as in Git repositories |
| HTML | main content, headings and tables |
| PDF, Word, Excel, PowerPoint | text with headings and tables; no OCR, so scanned pages yield nothing |
| Images | when image indexing is on for the crate |
| Anything else | skipped and listed on the run page |

Include and exclude globs are matched against the path below the folder of the source. The default size limit is 20 MB per file.
At most 5 million characters of one PDF or Office file are kept, and files embedded in them are not opened.

## Updates and deletions

Every run downloads all selected objects and re-indexes only those whose content changed. When an object no longer exists in the
bucket, the next run removes its document from the search. Changing the include or exclude globs removes nothing.

## Distributed deployments

Enable the `source-s3` role (`compose.distributed.yml`, or `roles.source-s3` in the Helm chart).
