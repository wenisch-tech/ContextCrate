# Nextcloud sources

A source of the type **Nextcloud** reads a folder of a Nextcloud, including every subfolder, and indexes the files.

## Set up

1. In Nextcloud, open **Settings → Security → Devices & sessions** and create an app password. It works with two-factor
   authentication and single sign-on, and can be revoked on its own.
2. **Sources → New source**, type *Nextcloud*. Enter the Nextcloud URL, your user name and the app password.
3. **Browse** to the folder and choose it, or type its path. Leave it blank to read all files of the account, which
   includes folders shared with it.
4. **New ingestion job**, then start the run or give the job a schedule.

The login is stored with the source, unlike Git and S3 credentials, because choosing the folder needs it. It is never
returned by the pages, the API or a crate export, and it is stored unencrypted in the database. After importing a crate,
enter the app password in the source again and enable its jobs.

A Nextcloud in a private network is refused unless `CONTEXTCRATE_CRAWLER_ALLOW_PRIVATE_NETWORKS=true`.

Everyone with access to the crate can search what was read. Nextcloud permissions are not carried over, so use an account
that sees only what the crate's members may see.

## Which files are read

The same as for [S3 and object storage](object-storage.md#which-files-are-read): Markdown, text, source code, HTML, PDF,
Word, Excel, PowerPoint and, when image indexing is on, images. Include and exclude globs are matched against the path
below the chosen folder. The default size limit is 20 MB per file.

## Updates and deletions

Every run downloads all selected files and re-indexes only those whose content changed. A deleted file leaves the search
with the next run; a moved or renamed one is indexed again under its new path. Nothing is removed unless every folder
could be listed. Public share links are not supported.

## Distributed deployments

Enable the `source-nextcloud` role (`compose.distributed.yml`, or `roles.source-nextcloud` in the Helm chart).
