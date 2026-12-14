/*
 * Copyright 2021 - 2026 Acosix GmbH
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package de.acosix.alfresco.transform.base.handler;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.MimeTypes;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

/**
 * @author Axel Faust
 */
public class VersionHandler extends Handler.Abstract
{

    private String version;

    public VersionHandler(final String defaultVersion)
    {
        super();
        this.version = defaultVersion;
    }

    /**
     * Updates the version information by replacing the currently set info, e.g. after a dynamic runtime check has been performed on
     * underlying software packages
     *
     * @param version
     *     the updated version information
     */
    public void setVersion(final String version)
    {
        this.version = version;
    }

    /**
     * Retrieves the currently set version information, which unless {@link #setVersion(String) changed} will be the version of the
     * application as set in its configuration file(s)
     *
     * @return the current version information
     */
    public String getVersion()
    {
        return this.version;
    }

    /**
     *
     * {@inheritDoc}
     */
    @Override
    public boolean handle(final Request request, final Response response, final Callback callback) throws Exception
    {
        final String path = request.getHttpURI().getCanonicalPath();
        if (path.equals("/version"))
        {
            if (request.getMethod().equals(HttpMethod.GET.name()))
            {
                response.setStatus(HttpStatus.OK_200);
                response.getHeaders().add(HttpHeader.CONTENT_TYPE, MimeTypes.Type.TEXT_PLAIN_UTF_8.asString());
                response.write(true, ByteBuffer.wrap(this.version.getBytes(StandardCharsets.UTF_8)), callback);
            }
            else
            {
                response.setStatus(HttpStatus.METHOD_NOT_ALLOWED_405);
            }
            callback.succeeded();
            return true;
        }
        return false;
    }

}
