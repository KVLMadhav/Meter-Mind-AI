<%@ page isErrorPage="true" %>
<%@ include file="header.jspf" %>
<h1>Error ${pageContext.errorData.statusCode}</h1>
<p class="card">The page could not be shown. <a href="<c:url value='/entries'/>">Back to the journal</a></p>
<%@ include file="footer.jspf" %>
