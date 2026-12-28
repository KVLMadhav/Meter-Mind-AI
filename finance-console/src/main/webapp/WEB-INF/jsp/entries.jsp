<%@ include file="header.jspf" %>
<h1>Journal</h1>
<c:choose>
  <c:when test="${empty entries}"><p class="card">No entries here yet. Finalize an invoice in MeterMind to see it posted.</p></c:when>
  <c:otherwise>
    <div class="scroll">
      <table>
        <thead><tr><th>Entry</th><th>Type</th><th>Invoice</th><th class="num">Amount</th><th>Status</th></tr></thead>
        <tbody>
          <c:forEach var="e" items="${entries}">
            <tr>
              <td><a href="<c:url value='/entries'><c:param name='id' value='${e.id}'/></c:url>">#${e.id}</a></td>
              <td><c:out value="${e.kind}"/></td>
              <td class="mono"><c:out value="${e.invoiceId}"/></td>
              <td class="num"><c:out value="${e.currency}"/>&nbsp;<fmt:formatNumber value="${e.amount}" minFractionDigits="2" maxFractionDigits="2"/></td>
              <td>${empty e.reversedBy ? 'Posted' : 'Reversed'}</td>
            </tr>
          </c:forEach>
        </tbody>
      </table>
    </div>
  </c:otherwise>
</c:choose>
<nav class="pages" aria-label="Pages">
  <c:if test="${page > 1}"><a href="<c:url value='/entries'><c:param name='page' value='${page - 1}'/></c:url>">Newer</a></c:if>
  <c:if test="${entries.size() == pageSize}"><a href="<c:url value='/entries'><c:param name='page' value='${page + 1}'/></c:url>">Older</a></c:if>
</nav>
<%@ include file="footer.jspf" %>
