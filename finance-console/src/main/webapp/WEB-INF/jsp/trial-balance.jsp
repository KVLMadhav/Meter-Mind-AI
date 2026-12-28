<%@ include file="header.jspf" %>
<h1>Trial balance</h1>
<c:set var="lines" value="${rows}"/>
<%@ include file="lines.jspf" %>
<c:forEach var="d" items="${differences}">
  <p class="${d.value.signum() == 0 ? 'ok' : 'error'}"><c:out value="${d.key}"/>: ${d.value.signum() == 0 ? 'debits equal credits' : 'OUT OF BALANCE'}</p>
</c:forEach>
<%@ include file="footer.jspf" %>
