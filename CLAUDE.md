# IPTV Player

See README.md for how the app works and REVIEW.md for what a change is judged on.

- Work on a branch and open a pull request. Never push to main: a commit without a passed review stops every release after it.
- Before you push: `./gradlew detekt --auto-correct`, then `./gradlew detekt lintDebug testDebugUnitTest`.
- When **Code**, **Phone** and **Review** are green on the last commit, merge with "squash". Merging a change in `app/src/main` or the build files sends it to every phone.
- A bug fix comes with a test that fails without it.
- Do not set a version. The release takes the next number.
- Do not add to `config/detekt-baseline.xml` or switch off a rule to get green. Fix the code, or say in the pull request why the rule is wrong.
- This repository is public: no keys, logins, or names of providers or testers in code, tests, commits, pull requests or comments.
- The signing key is not in here and must never be. Without it, builds are signed with a key of your own and do not install over the published app.
