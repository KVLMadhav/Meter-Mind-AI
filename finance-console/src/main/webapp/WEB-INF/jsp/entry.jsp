<%@ include file="header.jspf" %>
<h1>Entry #${entry.id}</h1>
<dl class="card">
  <dt>Type</dt><dd><c:out value="${entry.kind}"/></dd>
  <dt>Invoice</dt><dd class="mono"><c:out value="${entry.invoiceId}"/></dd>
  <dt>Posted</dt><dd><c:out value="${entry.postedAt}"/> by <c:out value="${entry.postedBy}"/></dd>
  <c:if test="${not empty entry.reason}"><dt>Reason</dt><dd><c:out value="${entry.reason}"/></dd></c:if>
  <c:if test="${not empty entry.reversedBy}">
    <dt>Reversed by</dt><dd><a href="<c:url value='/entries'><c:param name='id' value='${entry.reversedBy}'/></c:url>">#${entry.reversedBy}</a></dd>
  </c:if>
</dl>
<c:set var="lines" value="${entry.lines}"/>
<%@ include file="lines.jspf" %>
<c:if test="${entry.reversible}">
  <form method="post" action="<c:url value='/entries'/>" class="card narrow">
    <h2>Reverse this entry</h2>
    <p>A new entry with debit and credit swapped is posted. The original stays.</p>
    <input type="hidden" name="csrf" value="${sessionScope.csrf}">
    <input type="hidden" name="id" value="${entry.id}">
    <label>Reason <input name="reason" maxlength="200" required></label>
    <button>Post reversal</button>
  </form>
</c:if>
<%@ include file="footer.jspf" %>
