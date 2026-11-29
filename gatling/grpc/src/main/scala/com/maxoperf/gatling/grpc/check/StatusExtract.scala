// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.check

import com.maxoperf.gatling.grpc.check.GrpcResponse.GrpcStreamEnd
import io.gatling.commons.validation.{SuccessWrapper, Validation}
import io.gatling.core.Predef.value2Expression
import io.gatling.core.check.CheckBuilder.Find
import io.gatling.core.check.{CheckMaterializer, FindExtractor, Preparer}
import io.gatling.core.session.Session
import io.grpc.Status

private[gatling] object StatusExtract {

  val StatusDescription: Find[StatusExtract, Status, String] = new Find.Default(
    new FindExtractor[Status, String](
      name = "grpcStatusDescription",
      extractor = status => Option(status.getDescription).success
    ),
    true
  )

  val StatusCode: Find[StatusExtract, Status, Status.Code] = new Find.Default(
    new FindExtractor[Status, Status.Code](
      name = "grpcStatusCode",
      extractor = status => Some(status.getCode).success
    ),
    true
  )

  // Reached only when a status check runs, that is, when its condition (if any) holds.
  private def prepare(response: GrpcResponse[Any]): Validation[Status] = {
    response.statusChecked = true
    response.status.success
  }

  object Materializer extends CheckMaterializer[StatusExtract, GrpcCheck[Any], GrpcResponse[Any], Status](
    specializer = GrpcCheck(_, GrpcCheck.Status)
  ) {
    override protected def preparer: Preparer[GrpcResponse[Any], Status] = prepare(_)
  }

  object StreamMaterializer extends CheckMaterializer[StatusExtract, StreamCheck[GrpcStreamEnd], GrpcStreamEnd, Status](
    specializer = StreamCheck(_, GrpcCheck.Status)
  ) {
    override protected def preparer: Preparer[GrpcStreamEnd, Status] = prepare(_)
  }

  private val isOk = StatusCode.find.is(Status.Code.OK)
  val DefaultCheck: GrpcCheck[Any] = isOk.build(Materializer)
  val DefaultStreamCheck: StreamCheck[GrpcStreamEnd] = isOk.build(StreamMaterializer)

  // Put after configured status checks: the default one, unless one of them ran.
  val FallbackCheck: GrpcCheck[Any] = DefaultCheck.copy[Any](wrapped =
    DefaultCheck.wrapped.checkIf((response: GrpcResponse[Any], _: Session) => (!response.statusChecked).success))
  val FallbackStreamCheck: StreamCheck[GrpcStreamEnd] = DefaultStreamCheck.copy[GrpcStreamEnd](wrapped =
    DefaultStreamCheck.wrapped.checkIf((end: GrpcStreamEnd, _: Session) => (!end.statusChecked).success))

}

// phantom type for implicit materializer resolution
trait StatusExtract
