FROM ${docker.image.organisation}/alfresco-transform-base:${project.version}

# Chrome removed ability to use remote host for headless mode
# So we install the whole Chrome in this image
RUN curl -sSL https://dl-ssl.google.com/linux/linux_signing_key.pub | tee /etc/apt/trusted.gpg.d/google.asc \
  && echo "deb [arch=amd64] http://dl.google.com/linux/chrome/deb/ stable main" | tee -a /etc/apt/sources.list.d/google.list \
  && apt modernize-sources \
  && install_clean google-chrome-stable libappindicator3-1 libasound2t64 libatk-bridge2.0-0 libatk1.0-0 libcups2 libdbus-1-3 libgdk-pixbuf-xlib-2.0-0 libnspr4 libnss3 libx11-xcb1 libxcomposite1 libxdamage1 libxrandr2 xdg-utils fonts-liberation fonts-ipafont-gothic fonts-wqy-zenhei fonts-thai-tlwg fonts-kacst fonts-freefont-ttf libxss1 dbus

COPY ${project.build.finalName}-shaded.jar /var/lib/acosix-transformer/transformer-app.jar
COPY startChrome.sh startDBus.sh /tmp/

RUN groupadd -g 12001 chrome \
  && useradd -s /bin/false -d /home/chrome -g chrome -u 12001 -M chrome \
  && mkdir -p /home/chrome/headless /var/cache/chrome /etc/service/chrome /etc/service/dbus /var/run/dbus \
  && chown chrome:chrome /home/chrome /var/cache/chrome \
  && mv /tmp/startChrome.sh /etc/service/chrome/run \
  && mv /tmp/startDBus.sh /etc/service/dbus/run \
  && chmod +x /etc/service/chrome/run /etc/service/dbus/run

LABEL vendor="${docker.labels.vendor}" \
   ${docker.labels.namespace}.version="${project.version.majorVersion}.${project.version.minorVersion}.${project.version.incrementalVersion}" \
   ${docker.labels.namespace}.is-beta="" \
   ${docker.labels.namespace}.is-production="" \
   ${docker.labels.namespace}.release-date="${docker.labels.release-date}" \
   ${docker.labels.namespace}.maintainer="${docker.labels.maintainer}"