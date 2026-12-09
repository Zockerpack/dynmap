componentconstructors['chatbox'] = function(dynmap, configuration) {
	var me = this;

	if(dynmap.getBoolParameterByName("hidechat"))
		return;

	var maxMessages = 100;	/* bound on the kept message history */

	var chat = $('<div/>')
		.addClass('chat')
		.appendTo(dynmap.options.container);
	var messagelist = $('<div/>')
		.addClass('messagelist')
		.appendTo(chat);

	var chatinput = null;
	function sendMessage() {
		if(chatinput && (chatinput.val() != '')) {
			$(dynmap).trigger('sendchat', [chatinput.val()]);
			chatinput.val('');
		}
	}

	if (dynmap.options.allowwebchat) {
		if(dynmap.options.loggedin || !dynmap.options['webchat-requires-login']) {
			var inputrow = $('<div/>')
				.addClass('chatinputrow')
				.appendTo(chat);
			chatinput = $('<input/>')
				.addClass('chatinput')
				.attr({
					id: 'chatinput',
					type: 'text',
					placeholder: 'Send a message...',
					maxlength: dynmap.options.chatlengthlimit
				})
				.keydown(function(event) {
					if (event.keyCode == '13') {
						event.preventDefault();
						sendMessage();
					}
				})
				.appendTo(inputrow);
			$('<button/>')
				.addClass('chatsendbutton')
				.click(function(event) {
					sendMessage();
				})
				.text('Send')
				.appendTo(inputrow);
		}
		else {
			var login = $('<button/>').addClass('loginbutton').click(function(event) {
				window.location = 'login.html';
			}).text(dynmap.options['msg-chatrequireslogin']).appendTo(chat);
		}
	}

	var addrow = function(row) {
		messagelist.append(row);
		/* keep the history bounded */
		var children = messagelist.children();
		if (children.length > maxMessages) {
			children.slice(0, children.length - maxMessages).remove();
		}
		/* follow new messages, unless the user scrolled up */
		var distFromBottom = messagelist.scrollHeight() - messagelist.scrollTop() - messagelist.clientHeight();
		if (distFromBottom < 40) {
			messagelist.scrollTop(messagelist.scrollHeight());
		}
	};

	$(dynmap).bind('playerjoin', function(event, playername) {
		if ((dynmap.options.joinmessage.length > 0) && (playername.length > 0)) {
			addrow($('<div/>')
				.addClass('messagerow joinleave')
				.append(dynmap.options.joinmessage.replace('%playername%', playername))
				);
		}
		else if ((dynmap.options['msg-hiddennamejoin'].length > 0) && (playername.length == 0)) {
			addrow($('<div/>')
				.addClass('messagerow joinleave')
				.append(dynmap.options['msg-hiddennamejoin'])
				);
		}
	});

	$(dynmap).bind('playerquit', function(event, playername) {
		if ((dynmap.options.quitmessage.length > 0) && (playername.length > 0)) {
			addrow($('<div/>')
				.addClass('messagerow joinleave')
				.append(dynmap.options.quitmessage.replace('%playername%', playername))
				);
		}
		else if ((dynmap.options['msg-hiddennamequit'].length > 0) && (playername.length == 0)) {
			addrow($('<div/>')
				.addClass('messagerow joinleave')
				.append(dynmap.options['msg-hiddennamequit'])
				);
		}
	});

	$(dynmap).bind('chat', function(event, message) {
		var playerAccount = message.account;
		var messageRow = $('<div/>')
			.addClass('messagerow');

		var playerIconContainer = $('<span/>')
			.addClass('messageicon');

		if (message.source === 'player' && configuration.showplayerfaces &&
			playerAccount) {
			getMinecraftHead(playerAccount, 16, function(head) {
				messageRow.icon = $(head)
					.addClass('playerMessageIcon')
					.appendTo(playerIconContainer);
			});
		}

		var playerChannelContainer = '';
		if (message.channel) {
			playerChannelContainer = $('<span/>').addClass('messagetext channel')
			.text('[' + message.channel + '] ')
			.appendTo(messageRow);
		}

		if (message.source === 'player' && configuration.showworld && playerAccount) {
			var playerWorldContainer = $('<span/>')
				.addClass('messagetext world')
				.text('['+dynmap.players[playerAccount].location.world.name+']')
				.appendTo(messageRow);
		}

		var playerNameContainer = '';
		if(message.name) {
			playerNameContainer = $('<span/>').addClass('messagetext name').append(message.name + ': ');
		}

		var playerMessageContainer = $('<span/>')
			.addClass('messagetext')
			.text(chat_encoder(message));

		messageRow.append(playerIconContainer,playerChannelContainer,playerNameContainer,playerMessageContainer);
		addrow(messageRow);
	});
};