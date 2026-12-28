<%@ include file="header.jspf" %>
<h1>Sign in</h1>
<form method="post" action="<c:url value='/login'/>" class="card narrow">
  <input type="hidden" name="csrf" value="${sessionScope.csrf}">
  <label>User name <input name="user" autocomplete="username" required autofocus></label>
  <label>Password <input name="password" type="password" autocomplete="current-password" required></label>
  <button>Sign in</button>
</form>
<%@ include file="footer.jspf" %>
