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

import java.io.PrintWriter;

import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.MimeTypes;
import org.eclipse.jetty.io.content.ContentSinkOutputStream;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

import de.acosix.alfresco.transform.base.Registry;

/**
 * @author Axel Faust
 */
public class ConfigHandler extends Handler.Abstract
{

    private final Registry registry;

    public ConfigHandler(final Registry registry)
    {
        super();
        this.registry = registry;
    }

    /**
     *
     * {@inheritDoc}
     */
    @Override
    public boolean handle(final Request request, final Response response, final Callback callback) throws Exception
    {
        final String path = request.getHttpURI().getCanonicalPath();
        if (path.equals("/transform/config"))
        {
            if (request.getMethod().equals(HttpMethod.GET.name()))
            {
                response.setStatus(HttpStatus.OK_200);
                response.getHeaders().add(HttpHeader.CONTENT_TYPE, MimeTypes.Type.APPLICATION_JSON_UTF_8.asString());
                try (final PrintWriter writer = new PrintWriter(new ContentSinkOutputStream(response)))
                {
                    this.registry.writeTransformConfigJSON(writer);
                }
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
