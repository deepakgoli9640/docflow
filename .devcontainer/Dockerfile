# Base for the HPG codespace: Java 25 + Maven (devcontainers image).
# 3-25: the image's 1.x line stops at Java 21; Java 25 is published only under 3.x (1-25-bookworm does not exist).
FROM mcr.microsoft.com/devcontainers/java:3-25-bookworm

# The image ships a Yarn apt source whose signing key no longer verifies, so `apt-get update` fails with
# "The repository 'https://dl.yarnpkg.com/debian stable InRelease' is not signed", and the Docker-in-Docker
# and Node features (which run apt-get update) cannot install. Nothing here needs Yarn from apt.
RUN rm -f /etc/apt/sources.list.d/yarn.list /usr/share/keyrings/yarn-archive-keyring.gpg
