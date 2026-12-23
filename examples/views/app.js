// A JavaScript template: valid JS in your editor, filled in by the server.
const user = /*{{ user }}*/ null;
const todoCount = /*{{ count }}*/ 0;
/*{% if user %}*/
console.log("Hello " + user.name + ", you have " + todoCount + " todos");
/*{% endif %}*/
