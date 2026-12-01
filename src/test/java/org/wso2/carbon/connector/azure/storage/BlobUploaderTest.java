/*
 *  Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
 *
 *  WSO2 LLC. licenses this file to you under the Apache License,
 *  Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing,
 *  software distributed under the License is distributed on an
 *  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 *  KIND, either express or implied. See the License for the
 *  specific language governing permissions and limitations
 *  under the License.
 */

package org.wso2.carbon.connector.azure.storage;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.util.FluxUtil;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import org.apache.axiom.om.OMAbstractFactory;
import org.apache.axis2.context.ConfigurationContext;
import org.apache.axis2.engine.AxisConfiguration;
import org.apache.synapse.MessageContext;
import org.apache.synapse.SynapseException;
import org.apache.synapse.config.SynapseConfiguration;
import org.apache.synapse.core.axis2.Axis2MessageContext;
import org.apache.synapse.core.axis2.Axis2SynapseEnvironment;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;
import org.wso2.carbon.connector.azure.storage.connection.AzureStorageConnectionHandler;
import org.wso2.carbon.connector.azure.storage.connection.ConnectionConfiguration;
import org.wso2.carbon.connector.azure.storage.util.AzureConstants;
import org.wso2.carbon.connector.azure.storage.util.Error;
import org.wso2.carbon.connector.core.connection.ConnectionHandler;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests the overwriteBlob parameter of the uploadBlob operation. The Azure SDK talks to an in-memory blob service,
 * so no network access is needed.
 */
public class BlobUploaderTest {

    private static final AtomicInteger CONNECTION_COUNT = new AtomicInteger();
    private static final String CONTAINER = "container1";
    private static final String BLOB = "sample.txt";

    private FakeBlobService blobService;
    private String connectionName;
    private Path tempFile;

    @BeforeMethod
    public void setUp() throws Exception {

        blobService = new FakeBlobService();
        blobService.createContainer(CONTAINER);
        // A connection is never replaced once created, so each test uses its own.
        connectionName = "blobUploaderTest" + CONNECTION_COUNT.incrementAndGet();
        BlobServiceClient client = new BlobServiceClientBuilder()
                .httpClient(blobService)
                .connectionString("DefaultEndpointsProtocol=https;AccountName=testaccount;AccountKey="
                        + Base64.getEncoder().encodeToString("dummy-secret".getBytes(StandardCharsets.UTF_8)))
                .buildClient();
        ConnectionHandler.getConnectionHandler().createConnection(AzureConstants.CONNECTOR_NAME, connectionName,
                new AzureStorageConnectionHandler(new ConnectionConfiguration()) {
                    @Override
                    public BlobServiceClient getBlobServiceClient() {

                        return client;
                    }
                });
    }

    @AfterMethod
    public void tearDown() throws Exception {

        ConnectionHandler.getConnectionHandler().shutdownConnections(AzureConstants.CONNECTOR_NAME);
        if (tempFile != null) {
            Files.deleteIfExists(tempFile);
            tempFile = null;
        }
    }

    @DataProvider(name = "notOverwriting")
    public Object[][] notOverwriting() {

        return new Object[][]{{null}, {""}, {"false"}, {"no"}};
    }

    @Test(dataProvider = "notOverwriting")
    public void testUploadNewTextBlob(String overwriteBlob) throws Exception {

        assertSuccess(upload(textUpload("first", overwriteBlob)));
        Assert.assertEquals(blobService.content(CONTAINER, BLOB), "first");
    }

    @Test(dataProvider = "notOverwriting")
    public void testExistingTextBlobIsNotOverwrittenByDefault(String overwriteBlob) throws Exception {

        blobService.putBlob(CONTAINER, BLOB, "original");

        MessageContext messageContext = textUpload("updated", overwriteBlob);
        try {
            upload(messageContext);
            Assert.fail("Expected the upload to fail as the blob already exists");
        } catch (SynapseException expected) {
            Assert.assertEquals(messageContext.getProperty(AzureConstants.PROPERTY_ERROR_CODE),
                    Error.BLOB_STORAGE_ERROR.getErrorCode());
        }
        Assert.assertEquals(blobService.content(CONTAINER, BLOB), "original");
    }

    @DataProvider(name = "overwriting")
    public Object[][] overwriting() {

        return new Object[][]{{"true"}, {"TRUE"}, {" true "}};
    }

    @Test(dataProvider = "overwriting")
    public void testExistingTextBlobIsOverwritten(String overwriteBlob) throws Exception {

        blobService.putBlob(CONTAINER, BLOB, "original");

        assertSuccess(upload(textUpload("updated", overwriteBlob)));
        Assert.assertEquals(blobService.content(CONTAINER, BLOB), "updated");
    }

    @Test
    public void testExistingFileBlobIsNotOverwrittenByDefault() throws Exception {

        blobService.putBlob(CONTAINER, BLOB, "original");

        MessageContext messageContext = fileUpload("updated", null);
        try {
            upload(messageContext);
            Assert.fail("Expected the upload to fail as the blob already exists");
        } catch (SynapseException expected) {
            Assert.assertEquals(messageContext.getProperty(AzureConstants.PROPERTY_ERROR_CODE),
                    Error.BLOB_STORAGE_ERROR.getErrorCode());
        }
        Assert.assertEquals(blobService.content(CONTAINER, BLOB), "original");
    }

    @Test
    public void testExistingFileBlobIsOverwritten() throws Exception {

        blobService.putBlob(CONTAINER, BLOB, "original");

        assertSuccess(upload(fileUpload("updated", "true")));
        Assert.assertEquals(blobService.content(CONTAINER, BLOB), "updated");
    }

    private MessageContext textUpload(String content, String overwriteBlob) throws Exception {

        MessageContext messageContext = createMessageContext(overwriteBlob);
        messageContext.setProperty(AzureConstants.TEXT_CONTENT, content);
        return messageContext;
    }

    private MessageContext fileUpload(String content, String overwriteBlob) throws Exception {

        tempFile = Files.createTempFile("blob-uploader-test", ".txt");
        Files.write(tempFile, content.getBytes(StandardCharsets.UTF_8));
        MessageContext messageContext = createMessageContext(overwriteBlob);
        messageContext.setProperty(AzureConstants.FILE_PATH, tempFile.toString());
        return messageContext;
    }

    private MessageContext createMessageContext(String overwriteBlob) throws Exception {

        SynapseConfiguration synapseConfig = new SynapseConfiguration();
        ConfigurationContext configContext = new ConfigurationContext(new AxisConfiguration());
        MessageContext messageContext = new Axis2MessageContext(new org.apache.axis2.context.MessageContext(),
                synapseConfig, new Axis2SynapseEnvironment(configContext, synapseConfig));
        messageContext.setEnvelope(OMAbstractFactory.getSOAP11Factory().getDefaultEnvelope());
        messageContext.setProperty(AzureConstants.CONNECTION_NAME, connectionName);
        messageContext.setProperty(AzureConstants.CONTAINER_NAME, CONTAINER);
        messageContext.setProperty(AzureConstants.FILE_NAME, BLOB);
        messageContext.setProperty(AzureConstants.OVERWRITE_BLOB, overwriteBlob);
        return messageContext;
    }

    private static MessageContext upload(MessageContext messageContext) {

        new BlobUploader().connect(messageContext);
        return messageContext;
    }

    private static void assertSuccess(MessageContext messageContext) {

        String body = messageContext.getEnvelope().getBody().toString();
        Assert.assertTrue(body.contains("<success>true</success>"), "Unexpected response: " + body);
    }

    /**
     * Minimal in-memory Blob service. Like Azure, it rejects a blob upload with "If-None-Match: *" when the blob
     * already exists.
     */
    private static class FakeBlobService implements HttpClient {

        private static final String LAST_MODIFIED = "Mon, 30 Nov 2026 00:00:00 GMT";

        private final Map<String, String> blobs = new ConcurrentHashMap<>();
        private final List<String> containers = Collections.synchronizedList(new ArrayList<>());

        void createContainer(String container) {

            containers.add(container);
        }

        void putBlob(String container, String blob, String content) {

            blobs.put("/" + container + "/" + blob, content);
        }

        String content(String container, String blob) {

            return blobs.get("/" + container + "/" + blob);
        }

        @Override
        public Mono<HttpResponse> send(HttpRequest request) {

            String path = request.getUrl().getPath();
            String query = request.getUrl().getQuery();
            boolean containerRequest = query != null && query.contains("restype=container");

            if (containerRequest && request.getHttpMethod() == HttpMethod.GET) {
                return Mono.just(containers.contains(path.substring(1))
                        ? response(request, 200, null) : error(request, 404, "ContainerNotFound"));
            }
            if (!containerRequest && request.getHttpMethod() == HttpMethod.HEAD) {
                return Mono.just(blobs.containsKey(path)
                        ? response(request, 200, null) : error(request, 404, "BlobNotFound"));
            }
            if (!containerRequest && request.getHttpMethod() == HttpMethod.PUT && query == null) {
                if ("*".equals(request.getHeaders().getValue("If-None-Match")) && blobs.containsKey(path)) {
                    return Mono.just(error(request, 409, "BlobAlreadyExists"));
                }
                return FluxUtil.collectBytesInByteBufferStream(request.getBody())
                        .defaultIfEmpty(new byte[0])
                        .map(bytes -> {
                            blobs.put(path, new String(bytes, StandardCharsets.UTF_8));
                            return response(request, 201, null);
                        });
            }
            return Mono.just(error(request, 400, "UnsupportedByTestService"));
        }

        private static HttpResponse error(HttpRequest request, int status, String errorCode) {

            String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><Error><Code>" + errorCode + "</Code>"
                    + "<Message>" + errorCode + "</Message></Error>";
            HttpHeaders headers = new HttpHeaders()
                    .set("x-ms-error-code", errorCode)
                    .set("Content-Type", "application/xml");
            return new FakeResponse(request, status, headers, request.getHttpMethod() == HttpMethod.HEAD ? null : body);
        }

        private static HttpResponse response(HttpRequest request, int status, String body) {

            HttpHeaders headers = new HttpHeaders()
                    .set("ETag", "\"0x1\"")
                    .set("Last-Modified", LAST_MODIFIED)
                    .set("x-ms-request-server-encrypted", "true");
            return new FakeResponse(request, status, headers, body);
        }
    }

    private static class FakeResponse extends HttpResponse {

        private final int status;
        private final HttpHeaders headers;
        private final byte[] body;

        FakeResponse(HttpRequest request, int status, HttpHeaders headers, String body) {

            super(request);
            this.status = status;
            this.headers = headers;
            this.body = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            headers.set("Content-Length", String.valueOf(this.body.length));
        }

        @Override
        public int getStatusCode() {

            return status;
        }

        @Override
        public String getHeaderValue(String name) {

            return headers.getValue(name);
        }

        @Override
        public HttpHeaders getHeaders() {

            return headers;
        }

        @Override
        public Flux<ByteBuffer> getBody() {

            return body.length == 0 ? Flux.empty() : Flux.just(ByteBuffer.wrap(body));
        }

        @Override
        public Mono<byte[]> getBodyAsByteArray() {

            return Mono.just(body);
        }

        @Override
        public Mono<String> getBodyAsString() {

            return Mono.just(new String(body, StandardCharsets.UTF_8));
        }

        @Override
        public Mono<String> getBodyAsString(java.nio.charset.Charset charset) {

            return Mono.just(new String(body, charset));
        }
    }
}
