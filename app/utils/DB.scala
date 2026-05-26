/*
 * Copyright (c) 2018, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE.txt file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */

package utils

import javax.inject.Inject
import models.{ClaSignature, Contact}
import modules.Database
import play.api.Logger
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.model._
import java.util.Locale
import scala.collection.JavaConverters._
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal
import play.api.Configuration


class DB @Inject()(database: Database, config: Configuration)(implicit ec: ExecutionContext) {
  private val logger = Logger(getClass)
  private val dynamoDb = database.dynamoDb
  private val tableName = config.get[String]("aws.dynamodb.table")
  private val credentialRetryCount = 5
  private val credentialRetryDelay = 1.second
  private val credentialErrorCodes = Set(
    "ExpiredToken",
    "ExpiredTokenException",
    "InvalidAccessKeyId",
    "InvalidClientTokenId",
    "UnrecognizedClientException",
    "InvalidSignatureException",
    "SignatureDoesNotMatch"
  )
  private val credentialClientMessageFragments = Set(
    "unable to load credentials",
    "unable to load aws credentials",
    "cannot load credentials",
    "could not load credentials",
    "failed to load credentials",
    "no aws credentials",
    "aws credentials not found",
    "credentials provider",
    "credential provider",
    "expired token",
    "token has expired",
    "invalid security token"
  )

  private def withCredentialRetry[T](operation: String)(fn: => T): T = {
    var retries = 0
    while (true) {
      try {
        return fn
      } catch {
        case NonFatal(error) if isCredentialFailure(error) =>
          if (retries >= credentialRetryCount) {
            logger.error(s"Credential failure persisted after $credentialRetryCount retries during $operation. Crashing app for restart.", error)
            System.exit(1)
            throw new IllegalStateException("System.exit did not terminate process", error)
          }

          retries += 1
          logger.warn(s"Credential failure during $operation. Retrying $retries/$credentialRetryCount.", error)
          Thread.sleep(credentialRetryDelay.toMillis)
      }
    }

    throw new IllegalStateException(s"Retry loop terminated unexpectedly for $operation")
  }

  private def isCredentialFailure(error: Throwable): Boolean = error match {
    case sdkError: SdkClientException => isCredentialClientFailure(sdkError)
    case awsError: AwsServiceException =>
      Option(awsError.awsErrorDetails()).exists(d => credentialErrorCodes.contains(d.errorCode()))
    case other =>
      Option(other.getCause).exists(isCredentialFailure)
  }

  private def isCredentialClientFailure(error: SdkClientException): Boolean = {
    val message = Option(error.getMessage).getOrElse("").toLowerCase(Locale.ROOT)
    credentialClientMessageFragments.exists(message.contains)
  }

  def findContactByGitHubId(gitHubId: String): Future[Option[Contact]] = Future {
    val request = GetItemRequest.builder()
      .tableName(tableName)
      .key(Map("PK" -> AttributeValue.builder().s(s"CONTACT#$gitHubId").build()).asJava)
      .build()
    val result = withCredentialRetry("findContactByGitHubId/getItem") {
      dynamoDb.getItem(request)
    }
    if (result.hasItem) {
      val item = result.item().asScala
      Some(Contact(
        id = item.getOrElse("id", AttributeValue.builder().s("").build()).s(),
        firstName = Some(item.getOrElse("firstName", AttributeValue.builder().s("").build()).s()),
        lastName = item.getOrElse("lastName", AttributeValue.builder().s("").build()).s(),
        email = item.getOrElse("email", AttributeValue.builder().s("").build()).s(),
        gitHubId = gitHubId
      ))
    } else None
  }

  def createContact(contact: Contact): Future[Contact] = Future {
    val item = Map(
      "PK" -> AttributeValue.builder().s(s"CONTACT#${contact.gitHubId}").build(),
      "id" -> AttributeValue.builder().s(contact.id).build(),
      "firstName" -> AttributeValue.builder().s(contact.firstName.getOrElse("")).build(),
      "lastName" -> AttributeValue.builder().s(contact.lastName).build(),
      "email" -> AttributeValue.builder().s(contact.email).build()
    ).asJava
    val request = PutItemRequest.builder().tableName(tableName).item(item).build()
    withCredentialRetry("createContact/putItem") {
      dynamoDb.putItem(request)
    }
    contact
  }

  def createClaSignature(claSignature: ClaSignature): Future[ClaSignature] = Future {
    val item = Map(
      "PK" -> AttributeValue.builder().s(s"CLASIGNATURE#${claSignature.contactGitHubId}").build(),
      "id" -> AttributeValue.builder().s(claSignature.id).build(),
      "signedOn" -> AttributeValue.builder().s(claSignature.signedOn).build(),
      "claVersion" -> AttributeValue.builder().s(claSignature.claVersion).build(),
      "contactGitHubId" -> AttributeValue.builder().s(claSignature.contactGitHubId).build()
    ).asJava
    val request = PutItemRequest.builder().tableName(tableName).item(item).build()
    withCredentialRetry("createClaSignature/putItem") {
      dynamoDb.putItem(request)
    }
    claSignature
  }

  def findClaSignaturesByGitHubIds(gitHubIds: Set[GitHub.User]): Future[Set[ClaSignature]] = Future {
    gitHubIds.map { user =>
      val request = GetItemRequest.builder()
        .tableName(tableName)
        .key(Map("PK" -> AttributeValue.builder().s(s"CLASIGNATURE#${user.username}").build()).asJava)
        .build()
      val result = withCredentialRetry("findClaSignaturesByGitHubIds/getItem") {
        dynamoDb.getItem(request)
      }
      if (result.hasItem) {
        val item = result.item().asScala
        Some(ClaSignature(
          id = item.getOrElse("id", AttributeValue.builder().s("").build()).s(),
          signedOn = item.getOrElse("signedOn", AttributeValue.builder().s("").build()).s(),
          claVersion = item.getOrElse("claVersion", AttributeValue.builder().s("").build()).s(),
          contactGitHubId = item.getOrElse("contactGitHubId", AttributeValue.builder().s("").build()).s()
        ))
      } else None
    }.flatten.toSet
  }

}
