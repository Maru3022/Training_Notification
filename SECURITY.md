# Security notes

## Historical Gitleaks finding: Gmail SMTP App Password

Gitleaks reports one historical generic API-key finding in
`src/main/resources/application.properties`, commit
`48e669253fcb621b8636e030488566de21145f8e`, line 32. The repository owner has reported that the exposed Gmail App Password was revoked; this revocation has not been independently verified in this workflow.

The current application configuration reads the SMTP password only from
`SPRING_MAIL_PASSWORD`. The current source tree does not contain the old credential.

`.gitleaksignore` contains only the exact historical fingerprint for this retired credential. It does not disable generic API-key detection, current-tree scanning, or other history findings. The old value remains in published Git history; the exception is not a history rewrite and does not make that historical exposure disappear.

Before any production release, retain evidence that the old Google App Password is revoked. If the credential was ever used outside isolated development, verify that it is invalid and rotate any dependent account credentials. Provision any replacement only through the deployment secret manager as `SPRING_MAIL_PASSWORD`; never commit it.

The current-tree scan and full-history scan remain enabled.

### CI interpretation

The full-history scan currently has one exact, documented Gitleaks fingerprint exception for the retired credential above. Therefore a green CI result means that no other current-tree or historical findings were detected; it does **not** mean that the old credential has been erased from Git history. The exception is scoped to that single commit, path, rule, and line. Any different finding remains blocking. Removing this exception requires a coordinated history rewrite across every affected ref, clone, fork, and retained artifact, followed by a fresh full-history scan.
