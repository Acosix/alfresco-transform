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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.alfresco.transform.client.model.TransformReply;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.InputStreamResponseListener;
import org.eclipse.jetty.client.transport.HttpClientConnectionFactory;
import org.eclipse.jetty.client.transport.HttpClientTransportDynamic;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.MimeTypes;
import org.eclipse.jetty.http.MultiPart.Part;
import org.eclipse.jetty.http.MultiPartConfig;
import org.eclipse.jetty.http.MultiPartFormData;
import org.eclipse.jetty.io.ClientConnector;
import org.eclipse.jetty.io.content.ContentSinkOutputStream;
import org.eclipse.jetty.io.content.ContentSourceInputStream;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.Fields;
import org.eclipse.jetty.util.Promise;
import org.eclipse.jetty.util.UrlEncoded;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory.Client;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import de.acosix.alfresco.transform.base.Context;
import de.acosix.alfresco.transform.base.Registry;
import de.acosix.alfresco.transform.base.RequestConstants;
import de.acosix.alfresco.transform.base.SharedFileAccessException;
import de.acosix.alfresco.transform.base.SharedFileAccessor;
import de.acosix.alfresco.transform.base.StatusException;
import de.acosix.alfresco.transform.base.TransformationLog;
import de.acosix.alfresco.transform.base.TransformationLog.MutableEntry;
import de.acosix.alfresco.transform.base.Transformer;
import de.acosix.alfresco.transform.base.dto.TransformRequest;

/**
 * @author Axel Faust
 */
public class TransformHandler extends ContextAwareHandler
{

    private static final Logger LOGGER = LoggerFactory.getLogger(TransformHandler.class);

    private final Registry registry;

    private final TransformationLog transformationLog;

    private final long defaultTransformTimeout;

    private final SharedFileAccessor sharedFileAccessor;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    private final int directAccessUrlResponseReadTimeout;

    private final MultiPartConfig config;

    private final HttpClient directAccessUrlClient;

    public TransformHandler(final Context context, final Registry registry, final TransformationLog transformationLog,
            final SharedFileAccessor sharedFileAccessor)
    {
        super(context);
        this.registry = registry;
        this.transformationLog = transformationLog;
        this.sharedFileAccessor = sharedFileAccessor;

        this.defaultTransformTimeout = this.context.getLongProperty("application.default.transformTimeout",
                RequestConstants.DEFAULT_TRANSFORM_TIMEOUT, 1, Long.MAX_VALUE);

        final Path tempDirectory = context.createTempFileSubDirectory("multipartRequest");
        final long maxFileSize = context.getLongProperty("application.multipartRequest.maxFileSize", -1, -1, Long.MAX_VALUE);
        final long maxRequestSize = context.getLongProperty("application.multipartRequest.maxRequestSize", -1, -1, Long.MAX_VALUE);
        this.config = new MultiPartConfig.Builder().location(tempDirectory).maxPartSize(maxFileSize).maxMemoryPartSize(102400)
                .maxSize(maxRequestSize).build();

        this.directAccessUrlResponseReadTimeout = context.getIntegerProperty("directAccessUrl.responseTimeoutMillis", 5000, 0, 300000);

        // always support SSL since we don't know what kind of directAccessUrls will be provided
        final Client sslContextFactory = context.getSslContextFactory("directAccessUrl.ssl", SslContextFactory.Client::new);
        final ClientConnector clientConnector = new ClientConnector();
        clientConnector.setSslContextFactory(sslContextFactory);
        this.directAccessUrlClient = new HttpClient(new HttpClientTransportDynamic(clientConnector, HttpClientConnectionFactory.HTTP11));

        try
        {
            this.directAccessUrlClient.start();
        }
        catch (final Exception e)
        {
            throw new IllegalStateException("Failed to start client for direct access URLs", e);
        }
    }

    /**
     *
     * {@inheritDoc}
     */
    @Override
    public boolean handle(final Request request, final Response response, final Callback callback) throws Exception
    {
        final String path = request.getHttpURI().getCanonicalPath();
        if (path.equals("/transform"))
        {
            if (!request.getMethod().equals(HttpMethod.POST.name()))
            {
                throw new StatusException(HttpStatus.METHOD_NOT_ALLOWED_405, "Only POST requests supported on this endpoint");
            }

            final MutableEntry logEntry = this.transformationLog.startNewEntry();

            final HttpField contentType = request.getHeaders().getField(HttpHeader.CONTENT_TYPE);
            final String contentTypeStr = contentType.getValue();
            final MimeTypes.Type mimetype;
            if (contentTypeStr.contains(";"))
            {
                mimetype = MimeTypes.getBaseType(contentTypeStr.substring(0, contentTypeStr.indexOf(';')));
            }
            else
            {
                mimetype = MimeTypes.getBaseType(contentTypeStr);
            }

            switch (mimetype)
            {
                case MimeTypes.Type.MULTIPART_FORM_DATA:
                    this.handleMultiPartRequest(request, response, callback, logEntry);
                    break;
                case MimeTypes.Type.APPLICATION_JSON:
                    final Charset charset = MimeTypes.getCharsetFromContentType(contentType);
                    final boolean utf8 = StandardCharsets.UTF_8.equals(charset);
                    this.handleJSONRequest(utf8, request, response, callback, logEntry);
                    break;
                default:
                    LOGGER.debug("Rejecting transformation request with invalid request content type {} (mimetype {})",
                            contentTypeStr, mimetype);
                    throw new StatusException(HttpStatus.BAD_REQUEST_400,
                            "Only multipart/form-data or application/json requests supported on this endpoint");
            }
            return true;
        }
        return false;
    }

    private void handleMultiPartRequest(final Request request, final Response response, final Callback callback,
            final MutableEntry logEntry) throws IOException
    {
        final String contentType = request.getHeaders().get(HttpHeader.CONTENT_TYPE);
        final Fields parameters = new Fields();

        final AtomicReference<Part> filePart = new AtomicReference<>();

        MultiPartFormData.onParts(request, request, contentType, this.config, new Promise.Invocable<>()
        {

            @Override
            public void succeeded(final MultiPartFormData.Parts parts)
            {
                parts.forEach(part -> {
                    final HttpField contentDisposition = part.getHeaders().getField(HttpHeader.CONTENT_DISPOSITION);
                    final Charset charset = MimeTypes.getCharsetFromContentType(contentDisposition);
                    if ("file".equals(part.getName()))
                    {
                        filePart.set(part);
                    }
                    else
                    {
                        parameters.put(part.getName(), part.getContentAsString(charset));
                    }
                });
            }

            @Override
            public void failed(Throwable x)
            {
                Response.writeError(request, response, callback, HttpStatus.INTERNAL_SERVER_ERROR_500, x.getMessage());
            }
        });

        if (response.isCommitted())
        {
            return;
        }

        Part filePartRef = filePart.get();
        final String targetExtension = this.getParameter(parameters, RequestConstants.TARGET_EXTENSION, true);
        // Alfresco transformer apps have both mimetypes as non-required in API, which is a lie
        // if not provided, transformer registry lookup will report error later on
        // we require target mimetype and try to fall back on content type in provided file for source
        String sourceMimetype = this.getParameter(parameters, RequestConstants.SOURCE_MIMETYPE, false);
        if (filePartRef != null && (sourceMimetype == null || sourceMimetype.isBlank()))
        {
            sourceMimetype = MimeTypes
                    .getMimeTypeAsStringFromContentType(filePartRef.getHeaders().getField(HttpHeader.CONTENT_DISPOSITION));
        }
        final String targetMimetype = this.getParameter(parameters, RequestConstants.TARGET_MIMETYPE, true);
        final String timeout = this.getParameter(parameters, RequestConstants.TIMEOUT, false);
        final Long timeoutL = timeout != null && !timeout.isBlank() ? Long.parseLong(timeout) : null;
        final String directAccessUrl = this.getParameter(parameters, RequestConstants.DIRECT_ACCESS_URL, filePart == null);
        final Map<String, String> transformationRequestParameters = this.getTransformationRequestParameters(parameters);

        logEntry.recordRequestValues(sourceMimetype, -1, targetMimetype, transformationRequestParameters);
        LOGGER.debug(
                "Handling multipart/form-data transformation request from source mimetype {} to target {}, using extension {}, timeout {} and request parameters {}",
                sourceMimetype, targetMimetype, targetExtension, timeout != null ? timeout : "(default)", transformationRequestParameters);

        String sourceFileName = this.getParameter(parameters, RequestConstants.SOURCE_FILENAME, filePart == null);
        if (filePartRef != null && (sourceFileName == null || sourceFileName.isBlank()))
        {
            sourceFileName = this.getEffectiveSourceFileName(filePartRef);
        }

        Path sourceFile = null;
        Path targetFile = null;
        String targetFileName = null;
        try
        {
            boolean failed = false;
            try
            {
                if (directAccessUrl != null && !directAccessUrl.isBlank())
                {
                    sourceFile = this.prepareSourceFile(directAccessUrl, sourceFileName);
                }
                else
                {
                    sourceFile = this.prepareSourceFile(filePartRef, sourceFileName);
                }

                // sourceFile should now be in local temporary files, so there should be no IOException
                final long sourceSize = Files.size(sourceFile);
                // re-record since we now have a reliable source size
                logEntry.recordRequestValues(sourceMimetype, sourceSize, targetMimetype, transformationRequestParameters);

                targetFileName = this.getEffectiveTargetFileName(sourceFileName, targetExtension);
                targetFile = this.context.createTempFile("target_", "_" + targetFileName);

                this.doTransform(logEntry, sourceFile, sourceMimetype, targetFile, targetMimetype, timeoutL,
                        transformationRequestParameters);
            }
            catch (final StatusException stex)
            {
                final String messageWithCause = messageWithCause("Failed to perform transformation", stex);
                logEntry.setStatus(stex.getStatus(), messageWithCause);
                Response.writeError(request, response, callback, stex.getStatus(), messageWithCause);
                failed = true;
                LOGGER.debug("Transformation failed with code {}", stex.getStatus(), stex);
            }
            catch (final Exception ex)
            {
                final String messageWithCause = messageWithCause("Unexpected error during transformation request processing", ex);
                logEntry.setStatus(HttpStatus.INTERNAL_SERVER_ERROR_500, messageWithCause);
                Response.writeError(request, response, callback, HttpStatus.INTERNAL_SERVER_ERROR_500, messageWithCause);
                failed = true;
                LOGGER.debug("Transformation failed with unexpected error (sending 500)", ex);
            }

            if (!failed)
            {
                response.setStatus(HttpStatus.OK_200);
                final long targetSize = Files.size(targetFile);
                logEntry.recordResultSize(targetSize);
                response.getHeaders().add(HttpHeader.CONTENT_TYPE, targetMimetype).add(HttpHeader.CONTENT_LENGTH, targetSize).add(
                        HttpHeader.CONTENT_DISPOSITION,
                        "attachment; filename*= UTF-8''" + UrlEncoded.encodeString(targetFileName, StandardCharsets.UTF_8));

                try (final OutputStream os = new ContentSinkOutputStream(response))
                {
                    Files.copy(targetFile, os);
                }

                logEntry.setStatus(HttpStatus.OK_200);
                callback.succeeded();
            }

            this.transformationLog.closeCurrentEntry();
        }
        finally
        {
            this.context.discardTempFile(sourceFile);
            this.context.discardTempFile(targetFile);

        }
    }

    private void handleJSONRequest(final boolean utf8, final Request request, final Response response, final Callback callback,
            final MutableEntry logEntry) throws Exception
    {
        LOGGER.debug("Handling JSON transformation request in {}", utf8 ? "UTF-8" : "ISO-8859-1");

        TransformRequest transformRequest;

        try (final Reader reader = new InputStreamReader(Request.asInputStream(request),
                (utf8 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1).name()))
        {
            transformRequest = this.jsonMapper.readValue(reader, TransformRequest.class);
        }
        catch (final JsonProcessingException jsonEx)
        {
            throw new StatusException(HttpStatus.BAD_REQUEST_400, jsonEx.getMessage());
        }

        final TransformReply transformReply = new TransformReply();
        transformReply.setInternalContext(transformRequest.getInternalContext());
        transformReply.setRequestId(transformRequest.getRequestId());
        transformReply.setSourceReference(transformRequest.getSourceReference());
        transformReply.setSchema(transformRequest.getSchema());
        transformReply.setClientData(transformRequest.getClientData());

        // if not provided via request body but via request parameters
        // handle timeout for compatibility with how Alfresco transformers handle it (should really be in JSON there as well)
        final Fields requestFields = Request.getParameters(request);
        final String timeoutParam = this.getParameter(requestFields, "timeout", false);
        if (transformRequest.getTimeout() == null && timeoutParam != null && !timeoutParam.isBlank())
        {
            try
            {
                final Long timeout = Long.parseLong(timeoutParam);
                transformRequest.setTimeout(timeout);
            }
            catch (final NumberFormatException nex)
            {
                LOGGER.warn("Non-numeric timeout parameter value {} provided via request parameters", timeoutParam);
            }
        }

        logEntry.recordRequestValues(transformRequest.getSourceMediaType(),
                transformRequest.getSourceSize() != null ? transformRequest.getSourceSize() : -1, transformRequest.getTargetMediaType(),
                transformRequest.getTransformRequestOptions());
        LOGGER.debug(
                "Handling JSON transformation request for source file reference {} from source mimetype {} to target {}, using extension {}, timeout {} and request parameters {}",
                transformRequest.getSourceReference(), transformRequest.getSourceMediaType(), transformRequest.getTargetMediaType(),
                transformRequest.getTargetExtension(), transformRequest.getTimeout(), transformRequest.getTransformRequestOptions());

        this.validateTransformRequest(transformRequest, transformReply);

        if (!(transformReply.getStatus() >= 400 && transformReply.getStatus() <= 599))
        {
            Path sourceFile = null;
            Path targetFile = null;
            try
            {
                sourceFile = this.prepareSourceFile(transformRequest.getSourceReference());

                // sourceFile should now be in local temporary files, so there should be no IOException
                final long sourceSize = Files.size(sourceFile);
                // re-record since we now have a reliable source size
                logEntry.recordRequestValues(transformRequest.getSourceMediaType(), sourceSize, transformRequest.getTargetMediaType(),
                        transformRequest.getTransformRequestOptions());

                final String sourceFileName = sourceFile.getFileName().toString();
                final String targetFileName = this.getEffectiveTargetFileName(sourceFileName, transformRequest.getTargetExtension());
                targetFile = this.context.createTempFile("target_", "_" + targetFileName);

                this.doTransform(logEntry, sourceFile, transformRequest.getSourceMediaType(), targetFile,
                        transformRequest.getTargetMediaType(), transformRequest.getTimeout(),
                        transformRequest.getTransformRequestOptions());

                final String targetReference = this.sharedFileAccessor.saveFile(targetFile, transformRequest.getTargetMediaType());

                transformReply.setTargetReference(targetReference);
                transformReply.setStatus(HttpStatus.CREATED_201);
            }
            catch (final SharedFileAccessException shex)
            {
                transformReply.setStatus(HttpStatus.INTERNAL_SERVER_ERROR_500);
                final String priamryMessage = sourceFile == null ? "Failed to retrieve source file" : "Failed to store targetFile";
                transformReply.setErrorDetails(messageWithCause(priamryMessage, shex));
            }
            catch (final StatusException stex)
            {
                transformReply.setStatus(stex.getStatus());
                transformReply.setErrorDetails(messageWithCause("Failed to perform transformation", stex));
            }
            catch (final Exception ex)
            {
                transformReply.setStatus(HttpStatus.INTERNAL_SERVER_ERROR_500);
                transformReply.setErrorDetails(messageWithCause("Unexpected error during transformation request processing", ex));
            }
            finally
            {
                this.context.discardTempFile(sourceFile);
                this.context.discardTempFile(targetFile);
            }
        }

        logEntry.setStatus(transformReply.getStatus(), transformReply.getErrorDetails());
        LOGGER.debug("Sending {} response for JSON transformation - full reply: {}",
                transformReply.getStatus() == HttpStatus.CREATED_201 ? "success" : "error", transformReply);

        response.setStatus(transformReply.getStatus());
        response.getHeaders().add(HttpHeader.CONTENT_TYPE, MimeTypes.Type.APPLICATION_JSON_UTF_8.asString());
        try (final OutputStream os = new ContentSinkOutputStream(response))
        {
            this.jsonMapper.writeValue(os, transformReply);
        }

        this.transformationLog.closeCurrentEntry();
        callback.succeeded();
    }

    private String getEffectiveSourceFileName(final Part filePart)
    {
        String sourceFileName = filePart.getFileName();
        if (sourceFileName == null || sourceFileName.isBlank())
        {
            throw new StatusException(HttpStatus.BAD_REQUEST_400, "Source file name was not supplied");
        }
        final int lastSlashIdx = sourceFileName.indexOf('/');
        sourceFileName = lastSlashIdx != -1 ? sourceFileName.substring(lastSlashIdx + 1) : sourceFileName;
        return sourceFileName;
    }

    private String getEffectiveTargetFileName(final String sourceFileName, final String targetExtension)
    {
        final int lastDotIdx = sourceFileName.indexOf('.');
        final String targetFileName = (lastDotIdx != -1 ? sourceFileName.substring(0, lastDotIdx) : sourceFileName) + '.' + targetExtension;
        return targetFileName;
    }

    private Path prepareSourceFile(final String directAccessUrl, final String sourceFileName) throws IOException
    {
        LOGGER.debug("Preparing source file for {} from directAccessUrl {}", sourceFileName, directAccessUrl);
        final Path sourceFile = this.context.createTempFile("source_", "_" + sourceFileName);

        try
        {
            final InputStreamResponseListener listener = new InputStreamResponseListener();
            this.directAccessUrlClient.newRequest(directAccessUrl).method(HttpMethod.GET).send(listener);
            final org.eclipse.jetty.client.Response response = listener.get(this.directAccessUrlResponseReadTimeout, TimeUnit.MILLISECONDS);

            try (final InputStream is = listener.getInputStream())
            {
                final int status = response.getStatus();
                final String reason = response.getReason();
                if (status == HttpStatus.OK_200)
                {
                    final HttpFields headers = response.getHeaders();
                    final long size = headers.getLongField(HttpHeader.CONTENT_LENGTH);

                    try
                    {
                        Files.copy(is, sourceFile, StandardCopyOption.REPLACE_EXISTING);
                    }
                    catch (final IOException ioex)
                    {
                        final long usableSpace = sourceFile.toFile().getUsableSpace();
                        if (usableSpace <= size)
                        {
                            LOGGER.error("Not enough spasce available to store {} bytes from {} in {}", size, directAccessUrl, sourceFile);
                            throw new StatusException(HttpStatus.INSUFFICIENT_STORAGE_507,
                                    "Insufficient space to store the source file from directAccessUrl " + directAccessUrl, ioex);
                        }
                        throw new StatusException(HttpStatus.INTERNAL_SERVER_ERROR_500,
                                "Failed to retrieve source file from directAccessUrl " + directAccessUrl, ioex);
                    }

                    // there may not be a Content-Length header in the response, so we check the file size itself
                    final long fileSize = Files.size(sourceFile);
                    if (fileSize <= 0)
                    {
                        throw new StatusException(HttpStatus.INTERNAL_SERVER_ERROR_500,
                                "Failed to retrieve source file content from directAccessUrl " + directAccessUrl);
                    }

                    LOGGER.debug("Source file {} retrieved from directAccessUrl {} with {} bytes", sourceFile, directAccessUrl, size);
                }
                else
                {
                    final StringBuilder sb = new StringBuilder(128);
                    sb.append("Failed to retrieve source file from directAccessUrl ").append(directAccessUrl)
                            .append(" - received reponse with code ").append(status).append("(").append(reason).append(")");
                    throw new StatusException(HttpStatus.INTERNAL_SERVER_ERROR_500, sb.toString());
                }
            }
            catch (final IOException ignore)
            {
                // ignore - close input stream primarily as indicator to Jetty client components to discard any further received data
            }
        }
        catch (final InterruptedException | ExecutionException | TimeoutException e)
        {
            throw new StatusException(HttpStatus.INTERNAL_SERVER_ERROR_500,
                    "Failed to retrieve source file from directAccessUrl " + directAccessUrl, e);
        }

        return sourceFile;
    }

    private Path prepareSourceFile(final Part filePart, final String sourceFileName) throws IOException
    {
        LOGGER.debug("Preparing source file for {} from multipart data ", sourceFileName);
        final Path sourceFile = this.context.createTempFile("source_", "_" + sourceFileName);

        try (final InputStream is = new ContentSourceInputStream(filePart.getContentSource()))
        {
            Files.copy(is, sourceFile, StandardCopyOption.REPLACE_EXISTING);
        }
        catch (final IOException ioex)
        {
            final long usableSpace = sourceFile.toFile().getUsableSpace();
            final long requiredSpace = filePart.getLength();
            if (usableSpace <= requiredSpace)
            {
                LOGGER.error("Not enough space available to store {} bytes in {}", requiredSpace, sourceFile);
                throw new StatusException(HttpStatus.INSUFFICIENT_STORAGE_507, "Insufficient space to store the source file", ioex);
            }
            throw ioex;
        }
        return sourceFile;
    }

    private Path prepareSourceFile(final String sourceReference) throws IOException
    {
        final Path retrievedFile;

        try
        {
            retrievedFile = this.sharedFileAccessor.retrieveAsTemporyFile(sourceReference);
        }
        catch (final SharedFileAccessException shex)
        {
            if (shex.getStatus() == HttpStatus.INSUFFICIENT_STORAGE_507)
            {
                throw new StatusException(HttpStatus.INSUFFICIENT_STORAGE_507, "Insufficient space to store the source file", shex);
            }
            else if (shex.getStatus() == HttpStatus.NOT_FOUND_404)
            {
                throw new StatusException(HttpStatus.BAD_REQUEST_400, "Referenced source file does not exist in shared store", shex);
            }
            throw shex;
        }

        final String fileName = retrievedFile.getFileName().toString();
        final int lastDotIdx = fileName.lastIndexOf('.');
        final String extension = lastDotIdx != -1 ? fileName.substring(lastDotIdx + 1) : null;

        final Path sourceFile = this.context.createTempFile("source_", "." + extension);
        try
        {
            Files.move(retrievedFile, sourceFile);
        }
        catch (final IOException ioex)
        {
            final long usableSpace = sourceFile.toFile().getUsableSpace();
            final long requiredSpace = Files.size(retrievedFile);
            if (usableSpace <= requiredSpace)
            {
                LOGGER.error("Not enough space available to store {} bytes in {}", requiredSpace, sourceFile);
                throw new StatusException(HttpStatus.INSUFFICIENT_STORAGE_507, "Insufficient space to store the source file", ioex);
            }
            throw ioex;
        }
        return sourceFile;
    }

    private void doTransform(final MutableEntry logEntry, final Path sourceFile, final String sourceMimetype, final Path targetFile,
            final String targetMimetype, final Long timeout, final Map<String, String> transformerOptions) throws IOException
    {
        final long sourceSize = Files.size(sourceFile);

        final Optional<String> transformer = this.registry.findTransformer(sourceMimetype, sourceSize, targetMimetype, transformerOptions);
        if (transformer.isEmpty())
        {
            throw new StatusException(HttpStatus.BAD_REQUEST_400, "No transformers are able to handle the request");
        }

        final String transformerName = transformer.get();
        logEntry.recordSelectedTransformer(transformerName);

        final Map<String, String> effectiveTransformerOptions = new HashMap<>();
        effectiveTransformerOptions.putAll(this.registry.getDefaultOptions(transformerName));
        transformerOptions.entrySet().stream().filter(e -> e.getValue() != null && !e.getValue().isBlank())
                .forEach(e -> effectiveTransformerOptions.put(e.getKey(), e.getValue()));

        final Transformer transformerInstance = this.registry.getTransformer(transformerName);

        // this may be overridden within a transformer, e.g. if it has to do further request handling
        logEntry.markStartOfTransformation();

        try
        {
            transformerInstance.transform(sourceFile, sourceMimetype, targetFile, targetMimetype,
                    timeout != null ? timeout.longValue() : this.defaultTransformTimeout, effectiveTransformerOptions);
        }
        finally
        {
            if (logEntry.getTransformationDuration() == -1)
            {
                logEntry.markEndOfTransformation();
            }
        }
    }

    private String getParameter(final Fields requestFields, final String name, final boolean mandatory)
    {
        final String parameterValue = requestFields.getValue(name);

        if ((parameterValue == null || parameterValue.isBlank()) && mandatory)
        {
            LOGGER.debug("Rejecting transformation request with missing parameter {}", name);
            throw new StatusException(HttpStatus.BAD_REQUEST_400, name + " is a required request parameter");
        }

        return parameterValue;
    }

    private void validateTransformRequest(final TransformRequest request, final TransformReply reply)
    {
        // cannot use TransformRequestValidator as that relies on Spring framework validation which we do not include
        final List<String> errorDetails = new ArrayList<>();

        // do not validate requestId like Alfresco does - it is not used for anything other than mapping to reply
        if (request.getSourceReference() == null || request.getSourceReference().isBlank())
        {
            errorDetails.add("Source reference may not be null or blank");
        }
        if (request.getSourceSize() == null || request.getSourceSize() <= 0)
        {
            errorDetails.add("Source size may not be null or non-positive");
        }
        if (request.getSourceMediaType() == null || request.getSourceMediaType().isBlank())
        {
            errorDetails.add("Source media type may not be null or blank");
        }
        if (request.getTargetMediaType() == null || request.getTargetMediaType().isBlank())
        {
            errorDetails.add("Target media type may not be null or blank");
        }
        if (request.getTargetExtension() == null || request.getTargetExtension().isBlank())
        {
            errorDetails.add("Target extension may not be null or blank");
        }

        // do not validate clientData like Alfresco does - it is not used for anything other than mapping to reply
        // do not validate schema like Alfresco does - it is not used for anything other than mapping to reply

        if (request.getTimeout() != null && request.getTimeout() <= 0)
        {
            errorDetails.add("Timeout cannot be 0 or less if specified");
        }

        if (!errorDetails.isEmpty())
        {
            reply.setStatus(HttpStatus.BAD_REQUEST_400);
            reply.setErrorDetails(errorDetails.stream().collect(Collectors.joining(", ")));
        }
    }

    private Map<String, String> getTransformationRequestParameters(final Fields fields)
    {
        final Map<String, String> parameters = new HashMap<>();
        fields.getNames().forEach(name -> {
            final String parameterValue = fields.getValue(name);

            if (parameterValue != null && !parameterValue.isBlank())
            {
                parameters.put(name, parameterValue);
            }
        });

        return parameters;
    }

    // same as in Alfresco transformer - hard/impossible to differ if response should look roughly the same
    private static String messageWithCause(final String prefix, final Throwable e)
    {
        final StringBuilder sb = new StringBuilder();
        sb.append(prefix).append(" - ").append(e.getClass().getSimpleName()).append(": ").append(e.getMessage());

        Throwable cause = e.getCause();
        while (cause != null)
        {
            sb.append(", cause ").append(e.getClass().getSimpleName()).append(": ").append(e.getMessage());
            cause = cause.getCause();
        }

        return sb.toString();
    }
}
