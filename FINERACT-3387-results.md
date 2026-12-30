# FINERACT-3387 local comparison

These are pre-release fixtures for [PR #7581](https://github.com/apache/fineract/pull/7581). GitHub Actions did not run. The reference is the 1.17.0 snapshot with the marker changes from `d574fe9e2c`. The release tag did not exist for this test.

I ran the snapshot backend with the `liquibase-only` profile against an empty tenant store and tenant. I installed the XML on this branch separately with `AggregatedChangelogInstaller` into another empty pair on the same server. The MySQL files were used for both MySQL and MariaDB. I compared each pair with [the comparison script](scripts/compare-liquibase-aggregated-databases.sh) and [the exceptions list](.github/liquibase-aggregated-known-differences.txt), then ran the installer again with a different tenant description and rounding mode. The restart check fails if a checksum is rejected or the history grows.

The master includes are a fixture for `python3 scripts/check_aggregated_includes.py`. The standalone files have not been archived here. Do not use this branch as a release or start a backend against the combined tree. The isolated comparison excludes later standalone changes.

## Local output

```text
PostgreSQL 18.3
postgresql tenant-store schema: 87 lines, 0 different, 0 of them known
postgresql tenant-store data: 417 lines, 0 different, 0 of them known
postgresql tenant schema: 5704 lines, 2 different, 2 of them known
postgresql tenant data: 5312 lines, 0 different, 0 of them known
Restart passed

MySQL 8.4
mysql tenant-store schema: 88 lines, 0 different, 0 of them known
mysql tenant-store data: 417 lines, 0 different, 0 of them known
mysql tenant schema: 6220 lines, 0 different, 0 of them known
mysql tenant data: 2322 lines, 0 different, 0 of them known
Restart passed

MariaDB 12.2
mariadb tenant-store schema: 88 lines, 0 different, 0 of them known
mariadb tenant-store data: 417 lines, 0 different, 0 of them known
mariadb tenant schema: 6222 lines, 0 different, 0 of them known
mariadb tenant data: 2322 lines, 0 different, 0 of them known
Restart passed

```

The two PostgreSQL schema lines describe the old and new names of one sequence. The position matched.

## Reproduce

Use the manual Fineract CI entry point on `verify-3387-fixtures` on the fork when Actions is available. The [branch-only wrapper](.github/workflows/full-build-ci.yml) passes the marker commit to the [comparison workflow](.github/workflows/verify-liquibase-aggregated-diff.yml). The wrapper and generated files are excluded from the upstream PR.

## SHA-256 of the compared inputs

```text
16131310ad1fc4ba4807fde456cb23222198aa55e6c8423429385ccd5b751141  fineract-provider/src/main/resources/db/changelog/tenant/aggregated/mysql/ddl.xml
c7512b3fa6b5b478ee7eb1b772f530e7a54c9cdba1984f5573a3733f13588d38  fineract-provider/src/main/resources/db/changelog/tenant/aggregated/mysql/dml.xml
6503d77837fd4d5a0fa8b7bc13030727d0b469d5154fdeb2ddd22239fc3d3df8  fineract-provider/src/main/resources/db/changelog/tenant/aggregated/mysql/fk.xml
e9c92b67af200d0b7ca5caaa0c9a4569d2636ded3899f489c96e680b5b9e991b  fineract-provider/src/main/resources/db/changelog/tenant/aggregated/postgresql/ddl.xml
62c7c67f5668ce61f285b738959504aa993c03a0d6dfcc17b61b654d5ce25347  fineract-provider/src/main/resources/db/changelog/tenant/aggregated/postgresql/dml.xml
cafb0a9b2a3fd4a11b94e38313491d06db80130ddffd98f0c0504db9ef86e008  fineract-provider/src/main/resources/db/changelog/tenant/aggregated/postgresql/fk.xml
8d1e1bf2143769664c72c3d52ae1c9ef09e66545d907ea08de08dd5293753f89  fineract-provider/src/main/resources/db/changelog/tenant/guard.xml
11785e1b2a7d10a436cacb4d294249fa53ae66ab50341801e0cc467124a354ca  fineract-provider/src/main/resources/db/changelog/tenant-store/aggregated/default-tenant.xml
18e8d161d1bc3cf49472cc915c95b64c620109269c4906286bab525ea5f16df0  fineract-provider/src/main/resources/db/changelog/tenant-store/aggregated/mysql/ddl.xml
29e2a0cbf66e7494a4d302363b28afcb0781a75a6cd0e302b0c860bef9a92812  fineract-provider/src/main/resources/db/changelog/tenant-store/aggregated/mysql/dml.xml
31005af84b6e325f516c2f569dd0a9601ed3b50057a2f3c185cdb4a3df891fdc  fineract-provider/src/main/resources/db/changelog/tenant-store/aggregated/mysql/fk.xml
1e77ad2a73e80a6b225dd83b31eb932105a9fd7033dafed4741b20868a2cded5  fineract-provider/src/main/resources/db/changelog/tenant-store/aggregated/postgresql/ddl.xml
4370af701440c79898e78622d3baa340d41cab45c00320a936906e006abac48f  fineract-provider/src/main/resources/db/changelog/tenant-store/aggregated/postgresql/dml.xml
c89faea83cb3bfaf420b86a65ea8719434dea2d592398e167996593d3ebd3aba  fineract-provider/src/main/resources/db/changelog/tenant-store/aggregated/postgresql/fk.xml
b325adafa1dccba7c339b4801f60aea1e53328e87783ab831614c1f2f429d92c  fineract-provider/src/main/resources/db/changelog/tenant-store/guard.xml
```
