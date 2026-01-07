/*
 * © 2024-2025 SAP SE or an SAP affiliate company and cds-feature-attachments contributors.
 */
package com.sap.cds.feature.attachments.handler.applicationservice.modifyevents;

import static java.util.Objects.nonNull;
import static java.util.Objects.requireNonNull;

import com.sap.cds.feature.attachments.generated.cds4j.sap.attachments.Attachments;
import com.sap.cds.feature.attachments.generated.cds4j.sap.attachments.MediaData;
import com.sap.cds.feature.attachments.handler.applicationservice.transaction.ListenerProvider;
import com.sap.cds.feature.attachments.handler.common.ApplicationHandlerHelper;
import com.sap.cds.feature.attachments.service.AttachmentService;
import com.sap.cds.feature.attachments.service.model.service.AttachmentModificationResult;
import com.sap.cds.feature.attachments.service.model.service.CreateAttachmentInput;
import com.sap.cds.ql.cqn.Path;
import com.sap.cds.reflect.CdsAnnotation;
import com.sap.cds.reflect.CdsElement;
import com.sap.cds.reflect.CdsEntity;
import com.sap.cds.reflect.CdsModel;
import com.sap.cds.services.EventContext;
import com.sap.cds.services.ServiceException;
import com.sap.cds.services.changeset.ChangeSetListener;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The class {@link CreateAttachmentEvent} handles the creation of an attachment. It calls the
 * {@link AttachmentService} to create the attachment and registers the transaction listener to be
 * able to revert the creation in case of errors.
 */
public class CreateAttachmentEvent implements ModifyAttachmentEvent {

  private static final Logger logger = LoggerFactory.getLogger(CreateAttachmentEvent.class);

  private static final Map<String, Long> MULTIPLIERS = new HashMap<>();

  static {
    MULTIPLIERS.put("B", 1L);
    MULTIPLIERS.put("KB", MULTIPLIERS.get("B") * 1024);
    MULTIPLIERS.put("MB", MULTIPLIERS.get("KB") * 1024);
    MULTIPLIERS.put("GB", MULTIPLIERS.get("MB") * 1024);
    MULTIPLIERS.put("TB", MULTIPLIERS.get("GB") * 1024);
    MULTIPLIERS.put("PB", MULTIPLIERS.get("TB") * 1024);
    MULTIPLIERS.put("EB", MULTIPLIERS.get("PB") * 1024);
    MULTIPLIERS.put("ZB", MULTIPLIERS.get("EB") * 1024);
  }

  private final AttachmentService attachmentService;
  private final ListenerProvider listenerProvider;

  public CreateAttachmentEvent(
      AttachmentService attachmentService, ListenerProvider listenerProvider) {
    this.attachmentService =
        requireNonNull(attachmentService, "attachmentService must not be null");
    this.listenerProvider = requireNonNull(listenerProvider, "listenerProvider must not be null");
  }

  @Override
  public InputStream processEvent(
      Path path, InputStream content, Attachments attachment, EventContext eventContext) {
    logger.debug(
        "Calling attachment service with create event for entity {}",
        path.target().entity().getQualifiedName());

    validateAttachmentSize(eventContext);

    Map<String, Object> values = path.target().values();
    Map<String, Object> keys = ApplicationHandlerHelper.removeDraftKey(path.target().keys());
    Optional<String> mimeTypeOptional = getFieldValue(MediaData.MIME_TYPE, values, attachment);
    Optional<String> fileNameOptional = getFieldValue(MediaData.FILE_NAME, values, attachment);

    CreateAttachmentInput createEventInput =
        new CreateAttachmentInput(
            keys,
            path.target().entity(),
            fileNameOptional.orElse(null),
            mimeTypeOptional.orElse(null),
            content);
    AttachmentModificationResult result = attachmentService.createAttachment(createEventInput);
    ChangeSetListener createListener =
        listenerProvider.provideListener(result.contentId(), eventContext.getCdsRuntime());

    eventContext.getChangeSetContext().register(createListener);
    path.target().values().put(Attachments.CONTENT_ID, result.contentId());
    path.target().values().put(Attachments.STATUS, result.status());
    return result.isInternalStored() ? content : null;
  }

  /**
   * Checks the attachments size against the maximum defined by the annotation {@code
   * @Validation.Maximum}. If no annotation is present, any size is allowed. If the limit is
   * reached by the reported size of the content-length header the error is thrown.
   *
   * @param eventContext The event context containing request headers
   * @throws ServiceException if validation fails
   */
  private void validateAttachmentSize(EventContext eventContext) {
    CdsEntity attachmentEntity = eventContext.getTarget();
    String entityName = attachmentEntity.getQualifiedName();
    logger.info("validateAttachmentSize called for entity: {}", entityName);
    
    // First, try to find annotation on the composition element (like SDMUtils does for @SDM.Attachments)
    // This allows inline syntax: Composition of many Attachments @Validation.Maximum: '1MB'
    Optional<CdsAnnotation<Object>> validationMaxAnnotation = findAnnotationOnComposition(eventContext);
    
    // If not found on composition, check the content element for backward compatibility
    // This supports: annotate Books.attachments with { content @Validation.Maximum: '1MB'; }
    if (validationMaxAnnotation.isEmpty()) {
      var contentElement = attachmentEntity.findElement(MediaData.CONTENT);
      if (contentElement.isEmpty()) {
        logger.info("No content element found for entity: {}, skipping size validation", entityName);
        return;
      }
      validationMaxAnnotation = contentElement.get().findAnnotation("Validation.Maximum");
    }

    // If no annotation is present on either location, allow any size
    if (validationMaxAnnotation.isEmpty()) {
      logger.info("No @Validation.Maximum annotation found for entity: {}, allowing any size", entityName);
      return;
    }

    Object annotationValue = validationMaxAnnotation.get().getValue();
    logger.info("Found @Validation.Maximum annotation for entity: {} with value: {} (type: {})", 
        entityName, annotationValue, annotationValue != null ? annotationValue.getClass().getSimpleName() : "null");

    Long maxFileSize = sizeInBytes(annotationValue, entityName);

    // If we couldn't parse the size annotation, allow any size
    if (maxFileSize == null) {
      logger.warn("Could not parse @Validation.Maximum annotation value '{}' for entity: {}, allowing any size", 
          annotationValue, entityName);
      return;
    }

    logger.info("Maximum file size for entity {}: {} bytes ({} MB)", 
        entityName, maxFileSize, maxFileSize / (1024.0 * 1024.0));

    String contentLengthHeader = eventContext.getParameterInfo().getHeaders().get("content-length");
    logger.info("Content-Length header value: {}", contentLengthHeader);

    if (contentLengthHeader == null || contentLengthHeader.isEmpty()) {
      logger.error("Content-Length header is missing for entity: {}", entityName);
      throw new ServiceException("Content-Length header is missing");
    }

    long contentLength;
    try {
      contentLength = Long.parseLong(contentLengthHeader);
      logger.info("Parsed content length: {} bytes ({} MB)", contentLength, contentLength / (1024.0 * 1024.0));
    } catch (NumberFormatException e) {
      logger.error("Invalid Content-Length header value '{}' for entity: {}", contentLengthHeader, entityName, e);
      throw new ServiceException("Invalid Content-Length header: " + contentLengthHeader);
    }

    if (contentLength > maxFileSize) {
      String maxSizeFormatted = getMaxSizeFormatted(eventContext);
      logger.error("Attachment size validation failed for entity: {}. Content length: {} bytes ({} MB) exceeds maximum: {} bytes ({} MB, formatted as: {})",
          entityName, contentLength, contentLength / (1024.0 * 1024.0), 
          maxFileSize, maxFileSize / (1024.0 * 1024.0), maxSizeFormatted);
      throw new ServiceException(
          "Attachment size exceeds maximum allowed size of " + maxSizeFormatted);
    }

    logger.info("Attachment size validation passed for entity: {}. Content length: {} bytes is within maximum: {} bytes",
        entityName, contentLength, maxFileSize);
  }

  /**
   * Finds the @Validation.Maximum annotation on the composition element by looking at the
   * parent entity's compositions (same approach as SDMUtils for @SDM.Attachments).
   * This allows inline syntax like: Composition of many Attachments @Validation.Maximum: '1MB'
   *
   * @param eventContext The event context to get the model and attachment entity
   * @return The annotation if found on the composition element
   */
  private Optional<CdsAnnotation<Object>> findAnnotationOnComposition(EventContext eventContext) {
    CdsEntity attachmentEntity = eventContext.getTarget();
    CdsModel model = eventContext.getModel();
    String attachmentQualifiedName = attachmentEntity.getQualifiedName();
    
    logger.info("Looking for @Validation.Maximum annotation on composition for attachment entity: {}", 
        attachmentQualifiedName);
    
    // Extract parent entity name from qualified name (e.g., "AdminService.Books" from "AdminService.Books.attachments")
    int lastDot = attachmentQualifiedName.lastIndexOf('.');
    if (lastDot == -1) {
      logger.info("No parent entity found in qualified name: {}", attachmentQualifiedName);
      return Optional.empty();
    }
    
    String parentQualifiedName = attachmentQualifiedName.substring(0, lastDot);
    String compositionName = attachmentQualifiedName.substring(lastDot + 1);
    logger.info("Parent entity: {}, composition name: {}", parentQualifiedName, compositionName);
    
    // Get the parent entity from the model
    Optional<CdsEntity> parentEntityOpt = model.findEntity(parentQualifiedName);
    if (parentEntityOpt.isEmpty()) {
      logger.info("Parent entity not found in model: {}", parentQualifiedName);
      return Optional.empty();
    }
    
    CdsEntity parentEntity = parentEntityOpt.get();
    
    // Get the specific composition element by name
    Optional<CdsElement> compositionOpt = parentEntity.findElement(compositionName);
    if (compositionOpt.isEmpty()) {
      logger.info("Composition '{}' not found in parent entity '{}'", compositionName, parentQualifiedName);
      return Optional.empty();
    }
    
    CdsElement composition = compositionOpt.get();
    
    // Check for @Validation.Maximum annotation on the composition element
    Optional<CdsAnnotation<Object>> annotation = composition.findAnnotation("Validation.Maximum");
    if (annotation.isPresent()) {
      logger.info("Found @Validation.Maximum annotation on composition element: {}.{}",
          parentQualifiedName, compositionName);
    } else {
      logger.info("No @Validation.Maximum annotation found on composition: {}.{}", 
          parentQualifiedName, compositionName);
    }
    
    return annotation;
  }

  /**
   * Formats the maximum size for display in error messages.
   *
   * @param eventContext The event context to get the model and attachment entity
   * @return Formatted size string (e.g., "10MB")
   */
  private String getMaxSizeFormatted(EventContext eventContext) {
    // Check composition element first
    Optional<CdsAnnotation<Object>> validationMaxAnnotation = findAnnotationOnComposition(eventContext);
    
    // Fall back to content element
    if (validationMaxAnnotation.isEmpty()) {
      var contentElement = eventContext.getTarget().findElement(MediaData.CONTENT);
      if (contentElement.isPresent()) {
        validationMaxAnnotation = contentElement.get().findAnnotation("Validation.Maximum");
      }
    }

    if (validationMaxAnnotation.isEmpty()) {
      return "unlimited";
    }

    Object annotationValue = validationMaxAnnotation.get().getValue();
    if (annotationValue instanceof String) {
      return (String) annotationValue;
    } else if (annotationValue instanceof Number) {
      return annotationValue + "B";
    }

    return "unlimited";
  }

  /**
   * Converts a byte size string into the corresponding number.
   *
   * @param size The size value (can be a number or string like "20MB")
   * @param target The target entity name for logging purposes
   * @return Byte size or null if nothing was found
   */
  private Long sizeInBytes(Object size, String target) {
    logger.info("sizeInBytes called for target: {} with size value: {} (type: {})", 
        target, size, size != null ? size.getClass().getSimpleName() : "null");
    
    if (size == null || (!(size instanceof String) && !(size instanceof Number))) {
      logger.warn("Could not determine the maximum byte size for the content of {} - invalid type", target);
      return null;
    }

    if (size instanceof Number) {
      long bytes = ((Number) size).longValue();
      logger.info("Size is a number for target: {}, returning {} bytes", target, bytes);
      return bytes;
    }

    String sizeStr = (String) size;
    logger.info("Parsing size string '{}' for target: {}", sizeStr, target);

    double value;
    try {
      String numericPart = sizeStr.replaceAll("[^0-9.]", "");
      value = Double.parseDouble(numericPart);
      logger.info("Extracted numeric value: {} from string: {}", value, sizeStr);
    } catch (NumberFormatException e) {
      logger.warn("Could not parse numeric part from size string '{}' for the content of {}", sizeStr, target, e);
      return null;
    }

    if (Double.isNaN(value)) {
      logger.warn("Parsed value is NaN from size string '{}' for the content of {}", sizeStr, target);
      return null;
    }

    String unitMatches = sizeStr.toUpperCase().replaceAll("[^A-Z]", "");
    // Remove any optional "i" from the unit of measurement (ex, MiB).
    String unit = unitMatches.replace("I", "");
    logger.info("Extracted unit: '{}' (original: '{}') from string: {}", unit, unitMatches, sizeStr);

    if (unit.isEmpty()) {
      logger.warn("No unit found in size string '{}' for the content of {}", sizeStr, target);
      return null;
    }

    Long multiplier = MULTIPLIERS.get(unit);
    if (multiplier == null) {
      logger.warn("Unknown unit '{}' in size string '{}' for the content of {}. Valid units: B, KB, MB, GB, TB, PB, EB, ZB", 
          unit, sizeStr, target);
      return null;
    }

    long result = (long) (value * multiplier);
    logger.info("Calculated size for target {}: {} {} = {} bytes ({} MB)", 
        target, value, unit, result, result / (1024.0 * 1024.0));
    return result;
  }

  private static Optional<String> getFieldValue(
      String fieldName, Map<String, Object> values, Attachments attachment) {
    Object annotationValue = values.get(fieldName);
    Object value = nonNull(annotationValue) ? annotationValue : attachment.get(fieldName);
    return Optional.ofNullable((String) value);
  }
}
